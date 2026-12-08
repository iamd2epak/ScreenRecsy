package com.screenrecsy;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Checks GitHub Releases for a newer version and offers to download it.
 * Automatic check: at most once a day, silent on errors. Manual check: always shows a result.
 */
final class UpdateChecker {
    static final String REPO = "iamd2epak/ScreenRecsy";
    private static final String API = "https://api.github.com/repos/" + REPO + "/releases/latest";
    static final String RELEASES_PAGE = "https://github.com/" + REPO + "/releases/latest";
    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    private UpdateChecker() { }

    static void check(final Activity a, final boolean manual) {
        final SharedPreferences sp = a.getSharedPreferences("update", Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (!manual && now - sp.getLong("last", 0) < DAY_MS) return;
        sp.edit().putLong("last", now).apply();
        if (manual) Toast.makeText(a, "Checking for updates…", Toast.LENGTH_SHORT).show();

        new Thread(new Runnable() {
            @Override public void run() {
                final Release r = fetch();
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override public void run() {
                        if (a.isFinishing() || a.isDestroyed()) return;
                        String current = currentVersion(a);
                        if (r == null) {
                            if (manual) Toast.makeText(a, "Couldn't check for updates. Check your internet.", Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (compare(r.version, current) <= 0) {
                            if (manual) Toast.makeText(a, "You're on the latest version (" + current + ")", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (!manual && r.version.equals(sp.getString("skip", ""))) return;
                        show(a, r, current, sp);
                    }
                });
            }
        }, "update-check").start();
    }

    private static final class Release {
        String version, notes, apkUrl, pageUrl;
    }

    private static Release fetch() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(API).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("User-Agent", "ScreenRecsy-Android");
            if (c.getResponseCode() != 200) return null;
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            br.close();
            JSONObject o = new JSONObject(sb.toString());
            if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null;
            Release r = new Release();
            r.version = clean(o.optString("tag_name", ""));
            if (r.version.isEmpty()) return null;
            r.notes = o.optString("body", "").trim();
            r.pageUrl = o.optString("html_url", RELEASES_PAGE);
            JSONArray assets = o.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject as = assets.getJSONObject(i);
                    if (as.optString("name", "").toLowerCase().endsWith(".apk")) {
                        r.apkUrl = as.optString("browser_download_url", null);
                        break;
                    }
                }
            }
            return r;
        } catch (Throwable t) {
            Log.w("ScreenRecsy", "update check failed", t);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void show(final Activity a, final Release r, String current, final SharedPreferences sp) {
        String notes = r.notes;
        if (notes.length() > 600) notes = notes.substring(0, 600) + "…";
        String msg = "Version " + r.version + " is available (you have " + current + ")."
                + (notes.isEmpty() ? "" : "\n\n" + notes.replace("**", "").replace("`", ""));
        new AlertDialog.Builder(a)
                .setTitle("Update available")
                .setMessage(msg)
                .setPositiveButton("Download", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        open(a, r.apkUrl != null ? r.apkUrl : r.pageUrl);
                    }
                })
                .setNeutralButton("Skip this version", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        sp.edit().putString("skip", r.version).apply();
                    }
                })
                .setNegativeButton("Later", null)
                .show();
    }

    static void open(Activity a, String url) {
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(a, url, Toast.LENGTH_LONG).show();
        }
    }

    static String currentVersion(Context c) {
        try {
            return clean(c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName);
        } catch (Exception e) {
            return "0";
        }
    }

    private static String clean(String v) {
        v = v == null ? "" : v.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        return v;
    }

    /** Compares dotted versions like 1.2.10 vs 1.2.9. */
    static int compare(String a, String b) {
        String[] x = a.split("[.\\-+]"), y = b.split("[.\\-+]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    private static int num(String s) {
        try { return Integer.parseInt(s.replaceAll("[^0-9]", "")); } catch (Exception e) { return 0; }
    }
}
