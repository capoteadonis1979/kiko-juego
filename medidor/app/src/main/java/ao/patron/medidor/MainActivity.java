package ao.patron.medidor;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/** Medir con Cámara: medidas sobre una foto con referencia, y apuntando con la inclinación del teléfono. */
public class MainActivity extends Activity {
    private static final int PERM_CAM = 11, REQ_FOTO = 12;
    private static final String ORIGEN = "https://appassets.androidplatform.net";
    private WebView web;
    private PermissionRequest pideCam;
    private ValueCallback<Uri[]> pideFoto;
    private float corte = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this)).build();
        web = new WebView(this);
        web.setBackgroundColor(0xFF15140F);
        WebSettings s = web.getSettings();
        s.setTextZoom(100);
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        web.addJavascriptInterface(new Puente(), "KikoApp");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) { return loader.shouldInterceptRequest(r.getUrl()); }
            @Override
            public void onPageFinished(WebView v, String url) { ponCorte(); buscarActualizacion(); }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest r) {
                runOnUiThread(() -> {
                    if (!r.getOrigin().toString().startsWith(ORIGEN)) { r.deny(); return; }
                    if (tieneCam()) { r.grant(new String[]{ PermissionRequest.RESOURCE_VIDEO_CAPTURE }); return; }
                    if (pideCam != null) pideCam.deny();
                    pideCam = r; requestPermissions(new String[]{ Manifest.permission.CAMERA }, PERM_CAM);
                });
            }
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (pideFoto != null) pideFoto.onReceiveValue(null);
                pideFoto = cb;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT); i.addCategory(Intent.CATEGORY_OPENABLE); i.setType("image/*");
                    startActivityForResult(Intent.createChooser(i, "Elige la foto"), REQ_FOTO); return true;
                } catch (Exception e) { pideFoto = null; return false; }
            }
        });
        // altura del agujero de la cámara frontal, para que no tape los botones de arriba
        if (Build.VERSION.SDK_INT >= 28) web.setOnApplyWindowInsetsListener((v, in) -> {
            corte = in.getDisplayCutout() == null ? 0 : in.getDisplayCutout().getSafeInsetTop() / getResources().getDisplayMetrics().density;
            ponCorte(); return in;
        });
        setContentView(web);
        pantallaCompleta();
        web.loadUrl(ORIGEN + "/assets/www/index.html");
    }

    private void ponCorte() { js("document.documentElement.style.setProperty('--ct','" + corte + "px')"); }
    private boolean tieneCam() { return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED; }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        super.onRequestPermissionsResult(code, p, r);
        if (code != PERM_CAM || pideCam == null) return;
        PermissionRequest q = pideCam; pideCam = null;
        try { if (tieneCam()) q.grant(new String[]{ PermissionRequest.RESOURCE_VIDEO_CAPTURE }); else q.deny(); } catch (Exception ignored) { }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent d) {
        super.onActivityResult(req, res, d);
        if (req != REQ_FOTO || pideFoto == null) return;
        pideFoto.onReceiveValue(res == RESULT_OK && d != null && d.getData() != null ? new Uri[]{ d.getData() } : null);
        pideFoto = null;
    }

    public class Puente {
        @JavascriptInterface public void salir() { runOnUiThread(() -> finishAndRemoveTask()); }
        @JavascriptInterface public void vibra() { runOnUiThread(() -> { if (web != null) web.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); }); }
    }

    // ================= INCLINACIÓN =================
    // dirección a la que mira la cámara de atrás (eje -Z del teléfono) en el mundo: Z hacia arriba
    private SensorManager sm;
    private long ult = 0;
    private final float[] R = new float[9];
    private final SensorEventListener oye = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent e) {
            long t = System.currentTimeMillis(); if (t - ult < 30 || web == null) return; ult = t;
            SensorManager.getRotationMatrixFromVector(R, e.values);
            web.evaluateJavascript(String.format(Locale.US, "window.kikoDir&&kikoDir(%.5f,%.5f,%.5f)", -R[2], -R[5], -R[8]), null);
        }
        @Override public void onAccuracyChanged(Sensor s, int a) { }
    };
    private void sensorOn() {
        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE); if (sm == null) return;
        Sensor s = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        if (s == null) s = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (s != null) sm.registerListener(oye, s, SensorManager.SENSOR_DELAY_GAME);
    }

    // ================= ACTUALIZAR =================
    // al abrir, mira en GitHub si hay versión nueva; si la hay, pregunta, la descarga y abre el instalador
    private static final String UPD = "https://github.com/capoteadonis1979/kiko-juego/releases/download/medidor/";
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
            .setTitle("Versión nueva " + v)
            .setMessage("Hay una versión nueva de Medir con Cámara (tienes la " + miVersion() + ").\n¿La instalo ahora?")
            .setPositiveButton("ACTUALIZAR", (d, w) -> descargar(v))
            .setNegativeButton("DESPUÉS", null)
            .setOnDismissListener(d -> avisando = false)
            .show();
    }
    private void descargar(final String quiero) {
        final AlertDialog dlg = new AlertDialog.Builder(this).setTitle("Actualizando").setMessage("Descargando… 0%").setCancelable(false).create();
        dlg.show();
        new Thread(() -> {
            try {
                File dir = new File(getCacheDir(), "upd"); dir.mkdirs();
                File f = new File(dir, "MedirCamara.apk"); if (f.exists()) f.delete();
                HttpURLConnection c = (HttpURLConnection) new URL(UPD + "MedirCamara.apk?t=" + System.currentTimeMillis()).openConnection();
                c.setConnectTimeout(15000); c.setReadTimeout(30000); c.setInstanceFollowRedirects(true); c.setUseCaches(false);
                int total = c.getContentLength(), hecho = 0, ult = -1;
                try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(f)) {
                    byte[] buf = new byte[32768]; int n;
                    while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); hecho += n;
                        if (total > 0) { final int pc = (int) (hecho * 100L / total); if (pc != ult) { ult = pc; runOnUiThread(() -> dlg.setMessage("Descargando… " + pc + "%")); } } }
                }
                // comprobar que lo bajado es de verdad la última (si GitHub aún da la anterior, no se instala)
                String bajada = "0"; try { android.content.pm.PackageInfo pi = getPackageManager().getPackageArchiveInfo(f.getPath(), 0); if (pi != null && pi.versionName != null) bajada = pi.versionName; } catch (Exception ignored) { }
                if (compara(bajada, quiero) < 0) { f.delete(); runOnUiThread(() -> { dlg.dismiss(); new AlertDialog.Builder(this).setMessage("La versión " + quiero + " todavía se está subiendo. Prueba otra vez en un par de minutos.").setPositiveButton("OK", null).show(); }); return; }
                runOnUiThread(() -> { dlg.dismiss(); apkNueva = f; instalar(); });
            } catch (Exception e) {
                runOnUiThread(() -> { dlg.dismiss(); new AlertDialog.Builder(this).setMessage("No se pudo descargar la versión nueva. Revisa el internet y vuelve a abrir la app.").setPositiveButton("OK", null).show(); });
            }
        }).start();
    }
    private void instalar() {
        if (apkNueva == null) return;
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            esperaPermiso = true;
            new AlertDialog.Builder(this)
                .setMessage("Para actualizar, activa \"Permitir de esta fuente\" (instalar apps desconocidas) para Medir con Cámara y vuelve atrás.")
                .setPositiveButton("ABRIR AJUSTES", (d, w) -> {
                    try { startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()))); }
                    catch (Exception e) { try { startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS)); } catch (Exception ignored) { } }
                })
                .setNegativeButton("DESPUÉS", (d, w) -> esperaPermiso = false)
                .show();
            return;
        }
        try {
            Uri u = Uri.parse("content://ao.patron.medidor.apk/MedirCamara.apk");
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(u, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            new AlertDialog.Builder(this).setMessage("No se pudo abrir el instalador.").setPositiveButton("OK", null).show();
        }
    }

    private void js(String code) { runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); }); }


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
    public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) pantallaCompleta(); }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && web != null)
                web.evaluateJavascript("window.kikoBack?kikoBack():false", v -> { if (!"true".equals(v)) finish(); });
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    protected void onPause() { if (sm != null) sm.unregisterListener(oye); if (web != null) web.onPause(); super.onPause(); }

    @Override
    protected void onResume() {
        super.onResume(); if (web != null) web.onResume(); pantallaCompleta(); sensorOn();
        if (esperaPermiso && (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls())) { esperaPermiso = false; instalar(); }
        else if (!esperaPermiso && web != null && web.getProgress() >= 100) buscarActualizacion();
    }

    @Override
    protected void onDestroy() { if (web != null) { web.destroy(); web = null; } super.onDestroy(); }
}
