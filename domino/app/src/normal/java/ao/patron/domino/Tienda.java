package ao.patron.domino;

import android.app.Activity;

// Versión normal (GitHub/LG): no hay tienda; se cobra con el secretario (PayPal / USDT / BAI)
final class Tienda {
    interface Aviso { void estado(String st); }
    static final boolean AMAZON = false;
    static void iniciar(Activity a, Aviso av) { }
    static void refrescar() { }
    static void comprar(String plan) { }
}
