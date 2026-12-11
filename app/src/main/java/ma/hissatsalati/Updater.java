package ma.hissatsalati;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;

import androidx.core.content.FileProvider;
import androidx.core.content.pm.PackageInfoCompat;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mise à jour de l'application depuis GitHub Releases.
 *  - check()    : interroge l'API GitHub, lit l'étiquette de la dernière Release
 *                 (v<versionName>-<versionCode>) et la compare au build installé.
 *  - download() : récupère l'APK signé (connexion directe) dans le dossier privé
 *                 de l'application et suit l'avancement.
 *  - install()  : ouvre l'installateur Android sur le fichier téléchargé (permission
 *                 REQUEST_INSTALL_PACKAGES ; Android vérifie lui-même que la signature
 *                 est celle de la version déjà installée).
 * Les adresses sont fixes dans le code : la page web ne peut pas en imposer une autre.
 */
public final class Updater {
    static final String API_LATEST = "https://api.github.com/repos/Mrani-hub/hissat-salati/releases/latest";
    static final String APK_URL = "https://github.com/Mrani-hub/hissat-salati/releases/latest/download/hissat-salati.apk";
    static final String APK_NAME = "hissat-salati.apk";
    /** Étiquette publiée par le workflow, ex. v1.4-5 : on n'accepte que ce format. */
    private static final Pattern TAG = Pattern.compile("^v([0-9A-Za-z.]{1,20})-(\\d{1,9})$");
    private static final int MAX_BODY = 256 * 1024;
    private static final int TIMEOUT_MS = 10000;

    interface OnResult { void onResult(JSONObject r); }
    interface OnDownload {
        void onProgress(int pct);
        void onDone(File apk);
        void onError(String why);
    }

    private Updater() {}

    static String currentName(Context c) {
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return p.versionName == null ? "?" : p.versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    static long currentCode(Context c) {
        try {
            return PackageInfoCompat.getLongVersionCode(
                    c.getPackageManager().getPackageInfo(c.getPackageName(), 0));
        } catch (Exception e) {
            return 0;
        }
    }

    /** Interroge GitHub sur un fil séparé (jamais sur le fil d'interface). */
    static void check(Context c, OnResult cb) {
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            JSONObject out = new JSONObject();
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(API_LATEST).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(TIMEOUT_MS);
                conn.setReadTimeout(TIMEOUT_MS);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "hissat-salati/" + currentName(app));
                int code = conn.getResponseCode();
                if (code != 200) throw new Exception("HTTP " + code);
                JSONObject rel = new JSONObject(read(conn.getInputStream()));
                Matcher m = TAG.matcher(rel.optString("tag_name", ""));
                if (!m.matches()) throw new Exception("étiquette inconnue");
                String latest = m.group(1);
                long latestCode = Long.parseLong(m.group(2));
                long cur = currentCode(app);
                out.put("ok", true);
                out.put("current", currentName(app));
                out.put("currentCode", cur);
                out.put("latest", latest);
                out.put("latestCode", latestCode);
                out.put("available", latestCode > cur);
            } catch (Exception e) {
                try {
                    out.put("ok", false);
                    out.put("error", e.getMessage() == null ? "erreur" : e.getMessage());
                } catch (Exception ignored) {}
            } finally {
                if (conn != null) conn.disconnect();
            }
            cb.onResult(out);
        }).start();
    }

    private static String read(InputStream in) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        try {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) {
                sb.append(buf, 0, n);
                if (sb.length() > MAX_BODY) throw new Exception("réponse trop longue");
            }
            return sb.toString();
        } finally {
            r.close();
        }
    }

    /**
     * Télécharge l'APK directement (sans DownloadManager, qui pouvait rester bloqué à 0 %
     * selon les réglages du téléphone), appelle onProgress régulièrement, puis onDone ou
     * onError avec une raison lisible. Les rappels arrivent sur le fil principal.
     */
    static void download(Context c, final OnDownload cb) {
        final Context app = c.getApplicationContext();
        File dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) { cb.onError("stockage indisponible"); return; }
        final File target = new File(dir, APK_NAME);
        final File part = new File(dir, APK_NAME + ".part");
        final Handler h = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() { @Override public void run() {
            HttpURLConnection conn = null;
            try {
                String u = APK_URL;
                for (int i = 0; ; i++) {
                    if (i > 6) throw new Exception("trop de redirections");
                    conn = (HttpURLConnection) new URL(u).openConnection();
                    conn.setConnectTimeout(20000); conn.setReadTimeout(30000);
                    conn.setInstanceFollowRedirects(false);
                    conn.setRequestProperty("User-Agent", "hissat-salati");
                    int code = conn.getResponseCode();
                    if (code >= 300 && code < 400) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        if (loc == null) throw new Exception("redirection sans adresse");
                        u = new URL(new URL(u), loc).toString();
                        continue;
                    }
                    if (code != 200) throw new Exception("le serveur a répondu " + code);
                    break;
                }
                final long total = conn.getContentLengthLong();
                if (part.exists()) part.delete();
                InputStream in = conn.getInputStream();
                java.io.OutputStream out = new java.io.FileOutputStream(part);
                byte[] buf = new byte[65536]; int n; long done = 0, last = 0;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n); done += n;
                    long now = System.currentTimeMillis();
                    if (now - last > 300 && total > 0) {
                        last = now; final int pct = (int) (done * 100 / total);
                        h.post(new Runnable() { @Override public void run() { cb.onProgress(pct); } });
                    }
                }
                out.close(); in.close();
                if (total > 0 && done != total) throw new Exception("téléchargement incomplet (" + done + "/" + total + ")");
                if (target.exists()) target.delete();
                if (!part.renameTo(target)) throw new Exception("écriture du fichier impossible");
                h.post(new Runnable() { @Override public void run() { cb.onProgress(100); cb.onDone(target); } });
            } catch (Exception e) {
                if (part.exists()) part.delete();
                final String why = e instanceof java.net.UnknownHostException ? "pas de connexion Internet"
                        : e instanceof java.net.SocketTimeoutException ? "connexion trop lente (délai dépassé)"
                        : (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                h.post(new Runnable() { @Override public void run() { cb.onError(why); } });
            } finally {
                if (conn != null) conn.disconnect();
            }
        }}).start();
    }

    /**
     * Numéro de build contenu dans un fichier APK, ou 0 s'il est illisible.
     * Sert à ne plus proposer un fichier déjà installé : après une mise à jour
     * réussie, l'APK téléchargé reste sur le téléphone.
     */
    static long archiveCode(Context c, File apk) {
        try {
            PackageInfo p = c.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            return p == null ? 0 : PackageInfoCompat.getLongVersionCode(p);
        } catch (Exception e) {
            return 0;
        }
    }

    /** Un APK est une archive zip : elle commence par les octets « PK ». */
    static boolean looksLikeApk(File f) {
        if (f == null || !f.isFile() || f.length() < 1024) return false;
        try (FileInputStream in = new FileInputStream(f)) {
            return in.read() == 'P' && in.read() == 'K';
        } catch (Exception e) {
            return false;
        }
    }

    /** Ouvre l'installateur Android sur l'APK téléchargé (l'utilisateur confirme lui-même). */
    static void install(Context c, File apk) {
        Uri u = FileProvider.getUriForFile(c, c.getPackageName() + ".fileprovider", apk);
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(u, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(i);
    }
}
