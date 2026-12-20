package ao.patron.domino;

import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;
import android.widget.Toast;
import android.provider.Settings;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import android.app.UiModeManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.provider.MediaStore;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.net.InterfaceAddress;
import java.net.SocketTimeoutException;
import java.util.concurrent.Executors;

/**
 * Dominó Cubano: en la tele la app es la mesa; en el móvil, la mano de fichas.
 * La tele abre un servidor en la Wi-Fi y avisa por difusión; cada móvil se conecta
 * y se intercambian mensajes de texto (una línea JSON por mensaje) en los dos sentidos.
 */
public class MainActivity extends Activity {
    private static final int TCP = 47810, UDP = 47811;
    private static final String BEACON = "DOMINOCUBANO";

    private WebView web;
    private boolean tv;
    private volatile boolean running = true;
    // Wi-Fi sin ahorro de energía mientras se juega: evita que los toques lleguen tarde a la tele
    private WifiManager.WifiLock wlock;
    private void wifiRapido() {
        try {
            if (wlock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm == null) return;
                wlock = wm.createWifiLock(Build.VERSION.SDK_INT >= 29 ? 4 : 3, "juego");
                wlock.setReferenceCounted(false);
            }
            if (!wlock.isHeld()) wlock.acquire();
        } catch (Exception ignored) { }
    }

    // ----- tele: servidor -----
    private ServerSocket server;
    private boolean hosting = false;
    private final ConcurrentHashMap<Integer, OutputStream> clients = new ConcurrentHashMap<>();
    private int clientSeq = 1;
    private final ExecutorService tx = Executors.newSingleThreadExecutor();

    // ----- móvil: conexión con la tele -----
    private volatile Socket ctrl;
    private volatile OutputStream ctrlOut;
    private volatile int ctrlGen = 0;
    private volatile String tiendaEstado = null;   // último estado de compra de Amazon (P / M / N)

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        UiModeManager um = (UiModeManager) getSystemService(Context.UI_MODE_SERVICE);
        tv = um != null && um.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
        musicaIncluida();

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .addPathHandler("/music/", new WebViewAssetLoader.InternalStoragePathHandler(this, musicDir()))
                .addPathHandler("/local/", path -> {   // música guardada en la tele/teléfono
                    try { int n = Integer.parseInt(path.replaceAll("[^0-9]", ""));
                        Uri u = locales.get(n);
                        String t = getContentResolver().getType(u); return new WebResourceResponse(t != null ? t : "audio/mpeg", null, getContentResolver().openInputStream(u));
                    } catch (Exception e) { return null; } })
                .build();

        web = new WebView(this);
        web.setBackgroundColor(0xFF0B1A12);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        web.addJavascriptInterface(new Puente(), "KikoApp");
        Tienda.iniciar(this, st -> { tiendaEstado = st; js("window.kikoAmz&&kikoAmz('" + st + "')"); });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }
            @Override
            public void onPageFinished(WebView v, String url) { notifyNet(); if (Tienda.AMAZON) { if (tiendaEstado != null) js("window.kikoAmz&&kikoAmz('" + tiendaEstado + "')"); } else buscarActualizacion(); }
        });
        setContentView(web);
        pantallaCompleta();
        web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html" + (tv ? "?tv=1" : ""));
    }

    // ================= MÚSICA DEL APARATO =================
    // el usuario elige una CARPETA (selector de Android); se guardan las canciones de esa carpeta y sus subcarpetas
    private static final int PERM_MUS = 77, REQ_CARPETA = 79, REQ_ARCHIVOS = 80;
    private final java.util.ArrayList<Uri> locales = new java.util.ArrayList<>();
    private String permMusica() { return Build.VERSION.SDK_INT >= 33 ? "android.permission.READ_MEDIA_AUDIO" : "android.permission.READ_EXTERNAL_STORAGE"; }
    private boolean tienePermMusica() { return Build.VERSION.SDK_INT < 23 || checkSelfPermission(permMusica()) == android.content.pm.PackageManager.PERMISSION_GRANTED; }
    private android.content.SharedPreferences prefs() { return getSharedPreferences("domino", MODE_PRIVATE); }
    private String lang() { String l = prefs().getString("lang", ""); if (l.isEmpty()) { String d = java.util.Locale.getDefault().getLanguage(); l = d.startsWith("es") ? "es" : d.startsWith("pt") ? "pt" : "en"; } return l; }
    private String tr(String es, String en, String pt) { String l = lang(); return "en".equals(l) ? en : "pt".equals(l) ? pt : es; }
    private void cancionesLocales(boolean pedir) {
        if (!pedir) {
            String m = prefs().getString("carpetaMS", null);
            if (m != null) { if (tienePermMusica()) cargarCarpetaMS(m, false); return; }
            String t = prefs().getString("carpetaMusica", null); if (t != null) listarCarpeta(Uri.parse(t), false); return;
        }
        // selector propio: solo se ven las carpetas que tienen música (nada de fotos ni videos)
        if (!tienePermMusica() && Build.VERSION.SDK_INT >= 23) { requestPermissions(new String[]{ permMusica() }, PERM_MUS); return; }
        listarCarpetasMS();
    }
    // carpeta de cada canción según Android (MediaStore): solo archivos de audio de 30 s o más
    private String carpetaDe(android.database.Cursor c, int iRel, int iData) {
        String f = null;
        try { if (iRel >= 0) f = c.getString(iRel); } catch (Exception ignored) { }
        if ((f == null || f.isEmpty()) && iData >= 0) { try { String d = c.getString(iData); if (d != null) { int k = d.lastIndexOf('/'); f = k > 0 ? d.substring(0, k) : d; } } catch (Exception ignored) { } }
        if (f == null) f = ""; while (f.endsWith("/")) f = f.substring(0, f.length() - 1);
        f = f.replaceFirst("^/storage/emulated/0/", "").replaceFirst("^/sdcard/", "");
        return f.isEmpty() ? tr("Música","Music","Música") : f;
    }
    private android.database.Cursor cursorAudio() {
        java.util.ArrayList<String> cols = new java.util.ArrayList<>(java.util.Arrays.asList(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.DATA));
        if (Build.VERSION.SDK_INT >= 29) cols.add("relative_path");
        return getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols.toArray(new String[0]),
                MediaStore.Audio.Media.DURATION + ">=30000", null, MediaStore.Audio.Media.DISPLAY_NAME + " ASC");
    }
    private void listarCarpetasMS() {
        new Thread(() -> {
            java.util.TreeMap<String, Integer> m = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER); int tot = 0;
            try (android.database.Cursor c = cursorAudio()) {
                if (c != null) { int iRel = c.getColumnIndex("relative_path"), iData = c.getColumnIndex(MediaStore.Audio.Media.DATA);
                    while (c.moveToNext()) { String f = carpetaDe(c, iRel, iData); Integer n = m.get(f); m.put(f, n == null ? 1 : n + 1); tot++; } }
            } catch (Exception ignored) { }
            org.json.JSONArray a = new org.json.JSONArray();
            try { for (java.util.Map.Entry<String, Integer> e : m.entrySet()) { JSONObject o = new JSONObject(); o.put("f", e.getKey()); o.put("n", e.getValue()); a.put(o); } } catch (Exception ignored) { }
            final String js = a.toString(); final int t = tot;
            runOnUiThread(() -> js("window.kikoFolders&&kikoFolders(" + JSONObject.quote(js) + "," + t + ")"));
        }).start();
    }
    private void cargarCarpetaMS(final String carpeta, final boolean pedido) {
        new Thread(() -> {
            java.util.ArrayList<Uri> us = new java.util.ArrayList<>(); java.util.ArrayList<String> ns = new java.util.ArrayList<>();
            try (android.database.Cursor c = cursorAudio()) {
                if (c != null) { int iRel = c.getColumnIndex("relative_path"), iData = c.getColumnIndex(MediaStore.Audio.Media.DATA);
                    while (c.moveToNext() && us.size() < 300) { if (!"*".equals(carpeta) && !carpeta.equalsIgnoreCase(carpetaDe(c, iRel, iData))) continue;
                        us.add(android.content.ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(0))); ns.add(c.getString(1)); } }
            } catch (Exception ignored) { }
            enviarLocales(us, ns, pedido ? "si" : "auto");
        }).start();
    }
    private void elegirCarpetaMS(String carpeta) { prefs().edit().putString("carpetaMS", carpeta).apply(); cargarCarpetaMS(carpeta, true); }
    private void viejoSelector() {
        try { Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE); startActivityForResult(i, REQ_CARPETA); return; } catch (Exception ignored) { }
        try { Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT); i.addCategory(Intent.CATEGORY_OPENABLE); i.setType("audio/*"); i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true); startActivityForResult(i, REQ_ARCHIVOS); return; } catch (Exception ignored) { }
        try { Intent i = new Intent(Intent.ACTION_GET_CONTENT); i.addCategory(Intent.CATEGORY_OPENABLE); i.setType("audio/*"); i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true); startActivityForResult(Intent.createChooser(i, "Elige la música"), REQ_ARCHIVOS); return; } catch (Exception ignored) { }
        // último recurso (aparatos sin selector de archivos): solo lo que Android marca como música
        if (!tienePermMusica() && Build.VERSION.SDK_INT >= 23) { requestPermissions(new String[]{ permMusica() }, PERM_MUS); return; }
        musicaDelSistema();
    }
    private void musicaDelSistema() {
        new Thread(() -> {
            java.util.ArrayList<Uri> us = new java.util.ArrayList<>(); java.util.ArrayList<String> ns = new java.util.ArrayList<>();
            try (android.database.Cursor c = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[]{ MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE },
                    MediaStore.Audio.Media.IS_MUSIC + "!=0 AND " + MediaStore.Audio.Media.DURATION + ">=60000", null, MediaStore.Audio.Media.TITLE + " ASC")) {
                if (c != null) while (c.moveToNext() && us.size() < 300) { us.add(android.content.ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(0))); ns.add(c.getString(1)); }
            } catch (Exception ignored) { }
            enviarLocales(us, ns, "si");
        }).start();
    }
    private void listarCarpeta(final Uri tree, final boolean pedido) {
        new Thread(() -> {
            java.util.ArrayList<Uri> us = new java.util.ArrayList<>(); java.util.ArrayList<String> ns = new java.util.ArrayList<>();
            try { recorrer(tree, android.provider.DocumentsContract.getTreeDocumentId(tree), 0, us, ns); } catch (Exception ignored) { }
            enviarLocales(us, ns, pedido ? "si" : "auto");
        }).start();
    }
    private void recorrer(Uri tree, String doc, int nivel, java.util.ArrayList<Uri> us, java.util.ArrayList<String> ns) {
        if (nivel > 4 || us.size() >= 300) return;
        Uri hijos = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, doc);
        try (android.database.Cursor c = getContentResolver().query(hijos, new String[]{
                android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID, android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE }, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String id = c.getString(0), nombre = c.getString(1), mime = c.getString(2);
                if (android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) recorrer(tree, id, nivel + 1, us, ns);
                else if (mime != null && mime.startsWith("audio/")) { us.add(android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id)); ns.add(nombre); }
            }
        } catch (Exception ignored) { }
    }
    private void enviarLocales(java.util.ArrayList<Uri> us, java.util.ArrayList<String> ns, String como) {
        org.json.JSONArray a = new org.json.JSONArray();
        java.util.ArrayList<Integer> orden = new java.util.ArrayList<>(); for (int k = 0; k < us.size(); k++) orden.add(k);
        java.util.Collections.sort(orden, (x, y) -> String.valueOf(ns.get(x)).compareToIgnoreCase(String.valueOf(ns.get(y))));
        java.util.ArrayList<Uri> nuevos = new java.util.ArrayList<>();
        try { for (int k : orden) { String n = String.valueOf(ns.get(k)).replaceAll("\\.[A-Za-z0-9]{2,4}$", ""); JSONObject o = new JSONObject(); o.put("id", nuevos.size()); o.put("t", n); a.put(o); nuevos.add(us.get(k)); } } catch (Exception ignored) { }
        runOnUiThread(() -> { locales.clear(); locales.addAll(nuevos); js("window.kikoLocal&&kikoLocal(" + JSONObject.quote(a.toString()) + ",'" + como + "')"); });
    }
    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == PERM_MUS) { if (res.length > 0 && res[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) listarCarpetasMS(); else js("window.kikoLocal&&kikoLocal('[]','no')"); }
    }

    // ================= MÚSICA =================
    // las canciones se bajan una sola vez de GitHub y quedan guardadas en el aparato
    private static final String MUS_URL = "https://github.com/capoteadonis1979/kiko-juego/releases/download/musica/";
    private volatile boolean bajandoMusica = false;
    private File musicDir() { File d = new File(getFilesDir(), "music"); d.mkdirs(); return d; }
    // canciones que vienen dentro del APK: se copian a la carpeta de música para que suenen sin bajar nada
    private void musicaIncluida() {
        try {
            String[] fs = getAssets().list("music");
            if (fs == null) return;
            for (String n : fs) {
                if (!n.endsWith(".mp3")) continue;
                File f = new File(musicDir(), n); if (f.exists() && f.length() > 100000) continue;
                File tmp = new File(musicDir(), n + ".part");
                try (InputStream in = getAssets().open("music/" + n); FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[65536]; int k; while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
                }
                if (!tmp.renameTo(f)) tmp.delete();
            }
        } catch (Exception ignored) {}
    }
    private String cancionesListas() {
        StringBuilder sb = new StringBuilder(); File[] fs = musicDir().listFiles();
        if (fs != null) for (File f : fs) if (f.getName().endsWith(".mp3") && f.length() > 100000) { if (sb.length() > 0) sb.append(','); sb.append(f.getName()); }
        return sb.toString();
    }
    private void bajarMusica(String lista) {
        if (bajandoMusica || lista == null) return; bajandoMusica = true;
        new Thread(() -> {
            try {
                for (String n : lista.split(",")) {
                    n = n.trim(); if (!n.matches("[0-9A-Za-z_-]+\\.mp3")) continue;
                    File f = new File(musicDir(), n); if (f.exists() && f.length() > 100000) continue;
                    File tmp = new File(musicDir(), n + ".part");
                    try {
                        HttpURLConnection c = (HttpURLConnection) new URL(MUS_URL + n).openConnection();
                        c.setConnectTimeout(15000); c.setReadTimeout(30000); c.setInstanceFollowRedirects(true);
                        if (c.getResponseCode() != 200) continue;
                        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                            byte[] buf = new byte[65536]; int k; while ((k = in.read(buf)) > 0) out.write(buf, 0, k);
                        }
                        if (tmp.length() > 100000 && tmp.renameTo(f)) js("window.kikoSong&&kikoSong(" + JSONObject.quote(n) + ")");
                    } catch (Exception e) { tmp.delete(); }
                }
            } finally { bajandoMusica = false; }
        }).start();
    }

    // ================= ACTUALIZAR =================
    // al abrir, mira en GitHub si hay versión nueva; si la hay, pregunta, la descarga y abre el instalador
    private static final String UPD = "https://github.com/capoteadonis1979/kiko-juego/releases/download/domino/";
    private File apkNueva = null;
    private boolean esperaPermiso = false, avisando = false;
    private long ultBusqueda = 0;

    private String miVersion() { try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "0"; } }
    private static int num(String t) { try { return Integer.parseInt(t.replaceAll("[^0-9]", "")); } catch (Exception e) { return 0; } }
    private static int compara(String a, String b) {
        String[] x = a.trim().split("\\."), y = b.trim().split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) { int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0; if (p != q) return p < q ? -1 : 1; }
        return 0;
    }
    private void buscarActualizacion() {
        long ahora = System.currentTimeMillis(); if (avisando || ahora - ultBusqueda < 60 * 1000L) return; ultBusqueda = ahora;
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(UPD + "version.txt?t=" + System.currentTimeMillis()).openConnection();
                c.setConnectTimeout(8000); c.setReadTimeout(8000); c.setUseCaches(false); c.setInstanceFollowRedirects(true);
                if (c.getResponseCode() != 200) return;
                BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream()));
                String v = r.readLine(); r.close();
                if (v == null) return; final String nv = v.trim();
                if (nv.length() > 0 && compara(nv, miVersion()) > 0) runOnUiThread(() -> ofrecer(nv));
            } catch (Exception ignored) { }
        }).start();
    }
    private void ofrecer(String v) {
        if (isFinishing() || avisando) return; avisando = true;
        new AlertDialog.Builder(this)
            .setTitle(tr("Versión nueva ","New version ","Versão nova ") + v)
            .setMessage(tr("Hay una versión nueva del Dominó Cubano TV (tienes la ","There is a new version of Cuban Dominoes TV (you have ","Há uma versão nova do Dominó Cubano TV (tens a ") + miVersion() + tr(").\n¿La instalo ahora?",").\nInstall it now?",").\nInstalo agora?"))
            .setPositiveButton(tr("ACTUALIZAR","UPDATE","ATUALIZAR"), (d, w) -> descargar(v))
            .setNegativeButton(tr("DESPUÉS","LATER","DEPOIS"), null)
            .setOnDismissListener(d -> avisando = false)
            .show();
    }
    private void descargar(final String quiero) {
        final AlertDialog dlg = new AlertDialog.Builder(this).setTitle(tr("Actualizando","Updating","A atualizar")).setMessage(tr("Descargando… ","Downloading… ","A baixar… ") + "0%").setCancelable(false).create();
        dlg.show();
        new Thread(() -> {
            try {
                File dir = new File(getCacheDir(), "upd"); dir.mkdirs();
                File f = new File(dir, "DominoCubano.apk"); if (f.exists()) f.delete();
                HttpURLConnection c = (HttpURLConnection) new URL(UPD + "DominoCubano.apk?t=" + System.currentTimeMillis()).openConnection();
                c.setConnectTimeout(15000); c.setReadTimeout(30000); c.setInstanceFollowRedirects(true); c.setUseCaches(false);
                int total = c.getContentLength(), hecho = 0, ult = -1;
                try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(f)) {
                    byte[] buf = new byte[32768]; int n;
                    while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); hecho += n;
                        if (total > 0) { final int pc = (int) (hecho * 100L / total); if (pc != ult) { ult = pc; runOnUiThread(() -> dlg.setMessage(tr("Descargando… ","Downloading… ","A baixar… ") + pc + "%")); } } }
                }
                // comprobar que lo bajado es de verdad la última (si GitHub aún da la anterior, no se instala)
                String bajada = "0"; try { android.content.pm.PackageInfo pi = getPackageManager().getPackageArchiveInfo(f.getPath(), 0); if (pi != null && pi.versionName != null) bajada = pi.versionName; } catch (Exception ignored) { }
                if (compara(bajada, quiero) < 0) { f.delete(); runOnUiThread(() -> { dlg.dismiss(); new AlertDialog.Builder(this).setMessage(tr("La versión ","Version ","A versão ") + quiero + tr(" todavía se está subiendo. Prueba otra vez en un par de minutos."," is still being uploaded. Try again in a couple of minutes."," ainda está a ser enviada. Tenta outra vez daqui a uns minutos.")).setPositiveButton("OK", null).show(); }); return; }
                runOnUiThread(() -> { dlg.dismiss(); apkNueva = f; instalar(); });
            } catch (Exception e) {
                runOnUiThread(() -> { dlg.dismiss(); new AlertDialog.Builder(this).setMessage(tr("No se pudo descargar la versión nueva. Revisa el internet y vuelve a abrir el juego.","Couldn't download the new version. Check the internet and open the game again.","Não foi possível baixar a versão nova. Verifica a internet e volta a abrir o jogo.")).setPositiveButton("OK", null).show(); });
            }
        }).start();
    }
    private void instalar() {
        if (apkNueva == null) return;
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            esperaPermiso = true;
            new AlertDialog.Builder(this)
                .setMessage(tr("Para actualizar, activa \"Permitir de esta fuente\" (instalar apps desconocidas) para Dominó Cubano TV y vuelve atrás.","To update, turn on \"Allow from this source\" (install unknown apps) for Cuban Dominoes TV and come back.","Para atualizar, ativa \"Permitir desta fonte\" (instalar apps desconhecidas) para o Dominó Cubano TV e volta atrás."))
                .setPositiveButton(tr("ABRIR AJUSTES","OPEN SETTINGS","ABRIR DEFINIÇÕES"), (d, w) -> {
                    try { startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()))); }
                    catch (Exception e) { try { startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS)); } catch (Exception ignored) { } }
                })
                .setNegativeButton(tr("DESPUÉS","LATER","DEPOIS"), (d, w) -> esperaPermiso = false)
                .show();
            return;
        }
        try {
            Uri u = Uri.parse("content://ao.patron.domino.apk/DominoCubano.apk");
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(u, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            new AlertDialog.Builder(this).setMessage("No se pudo abrir el instalador.").setPositiveButton("OK", null).show();
        }
    }

    private void js(String code) { runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); }); }

    // ================= TELE =================
    private synchronized void startHost() {
        if (hosting) return;
        hosting = true;
        wifiRapido();
        new Thread(() -> {
            try {
                server = new ServerSocket(); server.setReuseAddress(true); server.bind(new InetSocketAddress(TCP));
                while (running && hosting) {
                    Socket c = server.accept();
                    c.setTcpNoDelay(true);
                    final int id;
                    synchronized (this) { id = clientSeq++; }
                    clients.put(id, c.getOutputStream()); socks.put(id, c);
                    new Thread(() -> readClient(c, id)).start();
                }
            } catch (Exception ignored) { }
        }).start();
        new Thread(() -> {
            try (DatagramSocket ds = new DatagramSocket()) {
                ds.setBroadcast(true);
                byte[] msg = BEACON.getBytes();
                while (running && hosting) {
                    if (relayHost && lgOut == null) { Thread.sleep(1000); continue; }   // central LG: solo se anuncia cuando la tele LG ya está enganchada
                    try { ds.send(new DatagramPacket(msg, msg.length, InetAddress.getByName("255.255.255.255"), UDP)); } catch (Exception ignored) { }
                    try {
                        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces()))
                            for (InterfaceAddress ia : ni.getInterfaceAddresses())
                                if (ia.getBroadcast() != null) try { ds.send(new DatagramPacket(msg, msg.length, ia.getBroadcast(), UDP)); } catch (Exception ignored) { }
                    } catch (Exception ignored) { }
                    Thread.sleep(1000);
                }
            } catch (Exception ignored) { }
        }).start();
    }

    private void readClient(Socket c, int id) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            String line; boolean announced = false;
            while ((line = r.readLine()) != null) {
                if (line.length() > 120000) continue;
                if (!announced) { announced = true; peerEv(id, true); notifyNet(); }
                if (relayHost) { try { JSONObject o = new JSONObject(); o.put("k", "msg"); o.put("id", id); o.put("line", line); wsSend(o.toString()); } catch (Exception ignored) { } }
                else js("window.kikoMsg&&kikoMsg(" + id + "," + JSONObject.quote(line) + ")");
            }
            clients.remove(id); socks.remove(id);
            try { c.close(); } catch (Exception ignored) { }
            if (announced) { peerEv(id, false); notifyNet(); }
            return;
        } catch (Exception ignored) { }
        clients.remove(id); socks.remove(id);
        try { c.close(); } catch (Exception ignored) { }
        peerEv(id, false);
        notifyNet();
    }
    private void peerEv(int id, boolean on) {
        if (on) annIds.add(id); else annIds.remove(id);
        if (relayHost) wsSend("{\"k\":\"peer\",\"id\":" + id + ",\"on\":" + on + "}");
        else js("window.kikoPeer&&kikoPeer(" + id + "," + on + ")");
    }

    private void notifyNet() {
        if (relayHost) { wsSend("{\"k\":\"net\",\"n\":" + clients.size() + ",\"ip\":\"" + myIp() + "\",\"ips\":\"" + allIps() + "\"}"); return; }
        js("window.kikoNet&&kikoNet(" + clients.size() + ",'" + myIp() + "','" + allIps() + "')");
    }

    // ================= CENTRAL PARA TELE LG (webOS) =================
    // La tele LG no puede recibir a los teléfonos: este teléfono hace de central. La tele LG se engancha por WebSocket
    // (puerto WS) y los teléfonos se conectan aquí como si fuera la tele; todo lo que llega se pasa a la tele LG y al revés.
    private static final int WS = 47812;
    private volatile boolean relay = false, relayHost = false;
    private volatile OutputStream lgOut = null; private volatile Socket lgSock = null; private ServerSocket relaySrv = null;
    private final Object lgLock = new Object();
    private final java.util.Set<Integer> annIds = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Integer, Socket> socks = new ConcurrentHashMap<>();
    private synchronized void startRelay() {
        if (relay) return;
        relay = true; wifiRapido();
        new Thread(() -> {
            try (ServerSocket ss = new ServerSocket()) {
                ss.setReuseAddress(true); ss.bind(new InetSocketAddress(WS)); relaySrv = ss;
                while (running && relay) { final Socket c = ss.accept(); new Thread(() -> lgClient(c)).start(); }
            } catch (Exception ignored) { }
        }).start();
    }
    private synchronized void stopRelay() {
        relay = false;
        try { if (relaySrv != null) relaySrv.close(); } catch (Exception ignored) { }
        try { if (lgSock != null) lgSock.close(); } catch (Exception ignored) { }
        lgOut = null; lgSock = null;
        if (relayHost) {
            relayHost = false; hosting = false;
            try { if (server != null) server.close(); } catch (Exception ignored) { }
            for (Socket k : socks.values()) try { k.close(); } catch (Exception ignored) { }
            socks.clear(); clients.clear(); annIds.clear();
        }
    }
    private void lgClient(Socket c) {
        try {
            c.setTcpNoDelay(true);
            java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(c.getInputStream()));
            String key = null; StringBuilder ln = new StringBuilder(); int b, prev = -1; int lines = 0;
            while ((b = in.read()) >= 0) {        // cabecera HTTP del WebSocket
                if (b == '\n') { String l = ln.toString().trim(); ln.setLength(0); if (l.isEmpty()) break; if (++lines > 60) return;
                    int k = l.indexOf(':'); if (k > 0 && l.substring(0, k).trim().equalsIgnoreCase("Sec-WebSocket-Key")) key = l.substring(k + 1).trim(); }
                else if (b != '\r') { if (ln.length() < 4000) ln.append((char) b); }
            }
            if (key == null) { c.close(); return; }
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            String acc = Base64.encodeToString(md.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
            OutputStream out = c.getOutputStream();
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + acc + "\r\n\r\n").getBytes(StandardCharsets.UTF_8)); out.flush();
            synchronized (lgLock) { if (lgSock != null && lgSock != c) try { lgSock.close(); } catch (Exception ignored) { } lgSock = c; lgOut = out; }
            if (!relayHost) { relayHost = true; startHost(); }
            final String tvIp = c.getInetAddress().getHostAddress();
            js("window.kikoCtrl&&kikoCtrl('LG:on:" + tvIp + "')");
            notifyNet();
            for (Integer id : annIds) wsSend("{\"k\":\"peer\",\"id\":" + id + ",\"on\":true}");
            ByteArrayOutputStream msg = new ByteArrayOutputStream();
            while (true) {
                int b0 = in.read(); if (b0 < 0) break; int b1 = in.read(); if (b1 < 0) break;
                int op = b0 & 0x0f; boolean fin = (b0 & 0x80) != 0; long len = b1 & 0x7f;
                if (len == 126) len = in.readUnsignedShort(); else if (len == 127) len = in.readLong();
                if (len > 4_000_000) break;
                byte[] mk = new byte[4]; if ((b1 & 0x80) != 0) in.readFully(mk);
                byte[] p = new byte[(int) len]; in.readFully(p);
                if ((b1 & 0x80) != 0) for (int i = 0; i < p.length; i++) p[i] ^= mk[i & 3];
                if (op == 8) break;
                if (op == 9) { wsFrame(0x8A, p); continue; }
                if (op == 1 || op == 0) { msg.write(p); if (fin) { lgIn(new String(msg.toByteArray(), StandardCharsets.UTF_8)); msg.reset(); } }
            }
        } catch (Exception ignored) { }
        try { c.close(); } catch (Exception ignored) { }
        boolean was;
        synchronized (lgLock) { was = lgSock == c; if (was) { lgSock = null; lgOut = null; } }
        if (was) js("window.kikoCtrl&&kikoCtrl('LG:off')");
    }
    private void lgIn(String s) {
        try {
            JSONObject o = new JSONObject(s);
            if ("send".equals(o.optString("k"))) {
                final OutputStream o2 = clients.get(o.getInt("id")); if (o2 == null) return;
                final int id = o.getInt("id");
                final byte[] data = (o.getString("line").replace("\n", " ") + "\n").getBytes(StandardCharsets.UTF_8);
                tx.execute(() -> { try { o2.write(data); o2.flush(); } catch (Exception e) { clients.remove(id); } });
            }
        } catch (Exception ignored) { }
    }
    private void wsSend(String s) { wsFrame(0x81, s.getBytes(StandardCharsets.UTF_8)); }
    private void wsFrame(int head, byte[] d) {
        final OutputStream o = lgOut; if (o == null) return;
        tx.execute(() -> {
            synchronized (lgLock) {
                if (lgOut != o) return;
                try {
                    ByteArrayOutputStream f = new ByteArrayOutputStream(d.length + 10);
                    f.write(head);
                    if (d.length < 126) f.write(d.length);
                    else if (d.length < 65536) { f.write(126); f.write(d.length >> 8); f.write(d.length & 255); }
                    else { f.write(127); for (int i = 7; i >= 0; i--) f.write((int) (((long) d.length >> (8 * i)) & 255)); }
                    f.write(d, 0, d.length); o.write(f.toByteArray()); o.flush();
                } catch (Exception e) { try { if (lgSock != null) lgSock.close(); } catch (Exception ignored) { } }
            }
        });
    }

    // todas las direcciones de este aparato en la red local (para el QR de conectar)
    private String allIps() {
        StringBuilder sb = new StringBuilder(myIp());
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    String h = a.getHostAddress();
                    if (sb.indexOf(h) < 0) { if (sb.length() > 0) sb.append(','); sb.append(h); }
                }
            }
        } catch (Exception ignored) { }
        return sb.toString();
    }

    private String myIp() {
        String best = "", any = "";
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp()) continue;
                String n = ni.getName() == null ? "" : ni.getName();
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a.isLoopbackAddress() || !(a instanceof Inet4Address)) continue;
                    String h = a.getHostAddress();
                    if (any.isEmpty()) any = h;
                    if (a.isSiteLocalAddress() && (n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("eth"))) return h;
                    if (a.isSiteLocalAddress() && best.isEmpty()) best = h;
                }
            }
        } catch (Exception ignored) { }
        return !best.isEmpty() ? best : any;
    }

    // si no llega el aviso, se prueba cada dirección de la red Wi-Fi
    private void scanSubnet(String mine, AtomicReference<String> found, int gen) {
        if (mine == null || mine.lastIndexOf('.') < 0) return;
        String pre = mine.substring(0, mine.lastIndexOf('.') + 1);
        ExecutorService pool = Executors.newFixedThreadPool(64);
        for (int i = 1; i < 255; i++) {
            final String ip = pre + i;
            if (ip.equals(mine)) continue;
            pool.execute(() -> {
                if (found.get() != null || gen != ctrlGen) return;
                try (Socket s = new Socket()) { s.connect(new InetSocketAddress(ip, TCP), 700); found.compareAndSet(null, ip); } catch (Exception ignored) { }
            });
        }
        pool.shutdown();
        try { pool.awaitTermination(20, TimeUnit.SECONDS); } catch (Exception ignored) { }
    }

    private void closeCtrl() {
        try { if (ctrl != null) ctrl.close(); } catch (Exception ignored) { }
        ctrl = null; ctrlOut = null;
    }

    private void ctrlStatus(String m) { js("window.kikoCtrl&&kikoCtrl(" + JSONObject.quote(m) + ")"); }

    public class Puente {
        @JavascriptInterface
        public boolean isTV() { return tv; }

        // tienda donde se instaló: "amazon" (cobra Amazon) o "" (cobro propio)
        @JavascriptInterface
        public String tienda() { return Tienda.AMAZON ? "amazon" : ""; }
        @JavascriptInterface
        public void amzBuy(String plan) { runOnUiThread(() -> Tienda.comprar(plan)); }

        // idioma elegido en el juego (es / en / pt) para los avisos de Android
        @JavascriptInterface
        public void setLang(String l) { try { prefs().edit().putString("lang", l == null ? "" : l).apply(); } catch (Exception ignored) { } }

        // abre el teclado de la tele / el cel para escribir en un cuadro de texto
        @JavascriptInterface
        public void askText(String title, String value, String tag) {
            // cuadro nativo de Android para escribir (el teclado del TV funciona bien aquí)
            runOnUiThread(() -> {
                try {
                    final android.widget.EditText et = new android.widget.EditText(MainActivity.this);
                    et.setText(value == null ? "" : value); et.setSingleLine(true); et.setSelectAllOnFocus(true);
                    et.setFilters(new android.text.InputFilter[]{ new android.text.InputFilter.LengthFilter(14) });
                    et.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
                    android.widget.FrameLayout box = new android.widget.FrameLayout(MainActivity.this);
                    int p = (int) (20 * getResources().getDisplayMetrics().density); box.setPadding(p, p / 2, p, 0); box.addView(et);
                    final AlertDialog d = new AlertDialog.Builder(MainActivity.this).setTitle(title).setView(box)
                        .setPositiveButton(tr("GUARDAR","SAVE","GUARDAR"), (x, w) -> js("window.kikoText&&kikoText(" + JSONObject.quote(tag) + "," + JSONObject.quote(et.getText().toString()) + ")"))
                        .setNegativeButton(tr("CANCELAR","CANCEL","CANCELAR"), null).create();
                    et.setOnEditorActionListener((v, id, ev) -> { if (id == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) { d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); return true; } return false; });
                    if (d.getWindow() != null) d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
                    d.setOnShowListener(x -> { et.requestFocus(); et.selectAll(); });
                    d.show();
                } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface
        public String songsReady() { return cancionesListas(); }

        @JavascriptInterface
        public void exitApp() { runOnUiThread(() -> { if (Build.VERSION.SDK_INT >= 21) finishAndRemoveTask(); else finish(); }); }

        @JavascriptInterface
        public void openUrl(String url) { runOnUiThread(() -> { try { Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url)); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i); } catch (Exception e) { Toast.makeText(MainActivity.this, "No se pudo abrir WhatsApp", Toast.LENGTH_LONG).show(); } }); }

        @JavascriptInterface
        public void fetchSongs(String lista) { bajarMusica(lista); }

        @JavascriptInterface
        public void localSongs(boolean pedir) { runOnUiThread(() -> cancionesLocales(pedir)); }
        @JavascriptInterface
        public void musicFolder(String f) { if (f != null) runOnUiThread(() -> elegirCarpetaMS(f)); }

        @JavascriptInterface
        public void showKeyboard() {
            runOnUiThread(() -> { try { web.requestFocus(); android.view.inputmethod.InputMethodManager im = (android.view.inputmethod.InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE); if (im != null) im.showSoftInput(web, 0); } catch (Exception ignored) {} });
        }

        // identificador fijo del aparato (para el código de activación)
        @JavascriptInterface
        public String deviceId() {
            try { String a = android.provider.Settings.Secure.getString(getContentResolver(), android.provider.Settings.Secure.ANDROID_ID); return a == null ? "" : a; }
            catch (Exception e) { return ""; }
        }

        // tele → un móvil
        @JavascriptInterface
        public void sendTo(int id, String line) {
            final OutputStream o = clients.get(id);
            if (o == null) return;
            final byte[] data = (line.replace("\n", " ") + "\n").getBytes(StandardCharsets.UTF_8);
            tx.execute(() -> { try { o.write(data); o.flush(); } catch (Exception e) { clients.remove(id); } });
        }

        // móvil: buscar la tele y conectarse
        @JavascriptInterface
        public void ctrlStart(String manualIp) {
            final int gen = ++ctrlGen;
            closeCtrl();
            new Thread(() -> {
                WifiManager.MulticastLock lock = null;
                try {
                    String ip = manualIp == null ? "" : manualIp.trim();
                    // primero la última tele a la que se conectó: así entra al momento, sin buscar por toda la red
                    if (ip.isEmpty()) {
                        String last = prefs().getString("ultimaTele", "");
                        if (!last.isEmpty()) {
                            ctrlStatus("Conectando con la tele de la última vez...");
                            try (Socket t = new Socket()) { t.connect(new InetSocketAddress(last, TCP), 1500); ip = last; } catch (Exception ignored) { }
                            if (gen != ctrlGen) return;
                        }
                    }
                    if (ip.isEmpty()) {
                        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                        if (wm != null) { lock = wm.createMulticastLock("domino"); lock.setReferenceCounted(false); lock.acquire(); }
                        final String mine = myIp();
                        final AtomicReference<String> found = new AtomicReference<>(null);
                        ctrlStatus("Buscando la mesa en tu Wi-Fi...");
                        new Thread(() -> scanSubnet(mine, found, gen)).start();
                        try (DatagramSocket ds = new DatagramSocket(null)) {
                            ds.setReuseAddress(true); ds.setBroadcast(true);
                            ds.bind(new InetSocketAddress(UDP));
                            ds.setSoTimeout(400);
                            long end = System.currentTimeMillis() + 20000;
                            while (System.currentTimeMillis() < end && gen == ctrlGen && found.get() == null) {
                                DatagramPacket pk = new DatagramPacket(new byte[64], 64);
                                try { ds.receive(pk); } catch (SocketTimeoutException t) { continue; }
                                String from = pk.getAddress().getHostAddress();
                                if (new String(pk.getData(), 0, pk.getLength()).equals(BEACON) && !from.equals(mine)) { found.compareAndSet(null, from); }
                            }
                        } catch (Exception e) {
                            long end = System.currentTimeMillis() + 20000;
                            while (System.currentTimeMillis() < end && gen == ctrlGen && found.get() == null) Thread.sleep(200);
                        }
                        if (found.get() != null) ip = found.get();
                    }
                    if (gen != ctrlGen) return;
                    if (ip.isEmpty()) throw new Exception("sin tele");
                    Socket s2 = null;
                    for (String one : ip.split(",")) {          // el QR puede traer varias direcciones: se prueba cada una
                        one = one.trim(); if (one.isEmpty()) continue;
                        ctrlStatus("Conectando a " + one + "...");
                        Socket t = new Socket();
                        try { t.connect(new InetSocketAddress(one, TCP), 4000); s2 = t; ip = one; break; }
                        catch (Exception x) { try { t.close(); } catch (Exception ignored) { } }
                        if (gen != ctrlGen) return;
                    }
                    if (s2 == null) throw new Exception("no conecta");
                    s2.setTcpNoDelay(true);
                    if (gen != ctrlGen) { s2.close(); return; }
                    ctrl = s2; ctrlOut = s2.getOutputStream();
                    if (!ip.startsWith("127.")) prefs().edit().putString("ultimaTele", ip).apply();
                    wifiRapido();
                    ctrlStatus("OK:" + ip);
                    // escuchar lo que manda la tele
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(s2.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = r.readLine()) != null) js("window.kikoFromTV&&kikoFromTV(" + JSONObject.quote(line) + ")");
                    } catch (Exception ignored) { }
                    if (gen == ctrlGen) ctrlStatus("ERR:Se perdió la conexión con la tele. Pulsa EMPAREJAR.");
                } catch (Exception e) {
                    if (gen == ctrlGen) ctrlStatus("ERR:No encuentro la mesa. La mesa y este cel tienen que estar en la MISMA red Wi-Fi. Toca ESCANEAR QR y apunta al QR CONECTAR A LA MESA.");
                } finally { if (lock != null) try { lock.release(); } catch (Exception ignored) { } }
            }).start();
        }

        // móvil → tele
        @JavascriptInterface
        public void ctrlSendLine(String line) {
            final byte[] data = (line.replace("\n", " ") + "\n").getBytes(StandardCharsets.UTF_8);
            tx.execute(() -> {
                OutputStream o = ctrlOut;
                if (o == null) return;
                try { o.write(data); o.flush(); }
                catch (Exception e) { ctrlOut = null; ctrlStatus("ERR:Se perdió la conexión con la tele. Pulsa EMPAREJAR."); }
            });
        }

        // escáner de QR (el de Google, sin pedir permiso de cámara)
        @JavascriptInterface
        public void scanQR() {
            runOnUiThread(() -> {
                try {
                    com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions o = new com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
                            .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE).build();
                    com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(MainActivity.this, o).startScan()
                            .addOnSuccessListener(bc -> js("window.kikoQR&&kikoQR(" + JSONObject.quote(bc.getRawValue() == null ? "" : bc.getRawValue()) + ")"))
                            .addOnCanceledListener(() -> js("window.kikoQR&&kikoQR('')"))
                            .addOnFailureListener(e -> js("window.kikoQR&&kikoQR('ERR')"));
                } catch (Throwable e) { js("window.kikoQR&&kikoQR('ERR')"); }
            });
        }

        @JavascriptInterface
        public void startHost() { MainActivity.this.startHost(); notifyNet(); }
        @JavascriptInterface
        public void relayStart() { startRelay(); }
        @JavascriptInterface
        public void relayStop() { stopRelay(); }
        @JavascriptInterface
        public String relayIp() { return myIp(); }

        // foto del jugador con la cámara frontal (miniatura, sin permisos)
        @JavascriptInterface
        public void takePhoto() {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                    i.putExtra("android.intent.extras.CAMERA_FACING", 1);
                    i.putExtra("android.intent.extras.LENS_FACING_FRONT", 1);
                    i.putExtra("android.intent.extra.USE_FRONT_CAMERA", true);
                    startActivityForResult(i, 77);
                } catch (Exception e) {
                    try {
                        Intent g = new Intent(Intent.ACTION_GET_CONTENT); g.setType("image/*");
                        startActivityForResult(g, 78);
                    } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public void ctrlStop() { ctrlGen++; closeCtrl(); }

        @JavascriptInterface
        public void setPortrait(boolean p) {
            if (tv) return;
            runOnUiThread(() -> { setRequestedOrientation(p ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE); pantallaCompleta(); web.postDelayed(MainActivity.this::pantallaCompleta, 600); });
        }
    }

    @Override
    public void onConfigurationChanged(Configuration c) { super.onConfigurationChanged(c); pantallaCompleta(); if (web != null) web.postDelayed(this::pantallaCompleta, 500); }

    // pantalla completa: sin barra de notificaciones arriba ni botones abajo (también en Android 11 o más nuevo)
    private void pantallaCompleta() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                getWindow().setDecorFitsSystemWindows(false);
                android.view.WindowInsetsController ic = getWindow().getInsetsController();
                if (ic != null) {
                    ic.hide(android.view.WindowInsets.Type.statusBars() | android.view.WindowInsets.Type.navigationBars());
                    ic.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } catch (Exception ignored) { }
        }
        View d = getWindow().getDecorView();
        d.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        if (Build.VERSION.SDK_INT >= 28) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_CARPETA || req == REQ_ARCHIVOS) {
            if (res != RESULT_OK || data == null) { js("window.kikoLocal&&kikoLocal('[]','cancel')"); return; }
            if (req == REQ_CARPETA && data.getData() != null) {
                Uri t = data.getData();
                try { getContentResolver().takePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) { }
                prefs().edit().putString("carpetaMusica", t.toString()).apply();
                listarCarpeta(t, true); return;
            }
            java.util.ArrayList<Uri> us = new java.util.ArrayList<>(); java.util.ArrayList<String> ns = new java.util.ArrayList<>();
            if (data.getClipData() != null) for (int k = 0; k < data.getClipData().getItemCount(); k++) us.add(data.getClipData().getItemAt(k).getUri());
            else if (data.getData() != null) us.add(data.getData());
            for (Uri u : us) { String n = "Canción"; try (android.database.Cursor c = getContentResolver().query(u, new String[]{ android.provider.OpenableColumns.DISPLAY_NAME }, null, null, null)) { if (c != null && c.moveToFirst()) n = c.getString(0); } catch (Exception ignored) { } ns.add(n); }
            enviarLocales(us, ns, "si"); return;
        }
        if (res != RESULT_OK || data == null) return;
        try {
            Bitmap bm = null;
            if (req == 77 && data.getExtras() != null) bm = (Bitmap) data.getExtras().get("data");
            else if (req == 78 && data.getData() != null) bm = MediaStore.Images.Media.getBitmap(getContentResolver(), data.getData());
            if (bm == null) return;
            int m = Math.min(bm.getWidth(), bm.getHeight());
            Bitmap sq = Bitmap.createBitmap(bm, (bm.getWidth() - m) / 2, (bm.getHeight() - m) / 2, m, m);
            Bitmap sm2 = Bitmap.createScaledBitmap(sq, 160, 160, true);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            sm2.compress(Bitmap.CompressFormat.JPEG, 80, bo);
            String url = "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
            js("window.kikoPhoto&&kikoPhoto(" + JSONObject.quote(url) + ")");
        } catch (Exception ignored) { }
    }

    @Override
    public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) pantallaCompleta();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int c = e.getKeyCode();
        if (c == KeyEvent.KEYCODE_BACK || c == KeyEvent.KEYCODE_ESCAPE) {
            if (e.getAction() == KeyEvent.ACTION_UP && web != null)
                web.evaluateJavascript("window.kikoBack?kikoBack():false", v -> { if (!"true".equals(v)) finish(); });
            return true;
        }
        if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER || c == KeyEvent.KEYCODE_BUTTON_A || c == KeyEvent.KEYCODE_BUTTON_START) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) js("window.kikoKey&&kikoKey('a',true)");
            return true;
        }
        // flechas del mando: las maneja el juego (así van siempre al botón de ese lado)
        String dir = c == KeyEvent.KEYCODE_DPAD_LEFT ? "left" : c == KeyEvent.KEYCODE_DPAD_RIGHT ? "right" : c == KeyEvent.KEYCODE_DPAD_UP ? "up" : c == KeyEvent.KEYCODE_DPAD_DOWN ? "down" : null;
        if (dir != null) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) js("window.kikoKey&&kikoKey('" + dir + "',true)");
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    protected void onPause() { if (web != null) web.onPause(); super.onPause(); }

    @Override
    protected void onResume() { super.onResume(); if (Tienda.AMAZON && tiendaEstado != null) Tienda.refrescar(); if (web != null) web.onResume(); pantallaCompleta();
        if (esperaPermiso && (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls())) { esperaPermiso = false; instalar(); }
        else if (!esperaPermiso && web != null && web.getProgress() >= 100) buscarActualizacion(); }

    @Override
    protected void onDestroy() {
        try { if (wlock != null && wlock.isHeld()) wlock.release(); } catch (Exception ignored) { }
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        closeCtrl();
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }
}
