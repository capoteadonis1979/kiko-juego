package ao.patron.domino;

import android.app.Activity;

import com.amazon.device.iap.PurchasingListener;
import com.amazon.device.iap.PurchasingService;
import com.amazon.device.iap.model.FulfillmentResult;
import com.amazon.device.iap.model.ProductDataResponse;
import com.amazon.device.iap.model.ProductType;
import com.amazon.device.iap.model.PurchaseResponse;
import com.amazon.device.iap.model.PurchaseUpdatesResponse;
import com.amazon.device.iap.model.Receipt;
import com.amazon.device.iap.model.UserDataResponse;

// Versión Amazon (Fire TV): se cobra con el sistema de pago de Amazon (In-App Purchasing)
//  - "domino_siempre"  : compra única, PARA SIEMPRE (entitlement)
//  - "domino_mes"      : suscripción mensual (SKU padre; el período es "domino_mes_1m")
final class Tienda {
    interface Aviso { void estado(String st); }   // st: "P" para siempre, "M" mes activo, "N" nada, "ERR" fallo, "CANCEL"
    static final boolean AMAZON = true;
    static final String SKU_SIEMPRE = "domino_siempre", SKU_MES = "domino_mes", SKU_MES_TERM = "domino_mes_1m";
    private static Aviso aviso;
    private static boolean perm = false, mes = false;

    static void iniciar(Activity a, Aviso av) {
        aviso = av;
        PurchasingService.registerListener(a.getApplicationContext(), new PurchasingListener() {
            @Override public void onUserDataResponse(UserDataResponse r) { }
            @Override public void onProductDataResponse(ProductDataResponse r) { }
            @Override public void onPurchaseResponse(PurchaseResponse r) {
                switch (r.getRequestStatus()) {
                    case SUCCESSFUL: case ALREADY_PURCHASED:
                        if (r.getReceipt() != null) recibo(r.getReceipt());
                        else refrescar();
                        avisar(); break;
                    case INVALID_SKU: case NOT_SUPPORTED: case FAILED: default:
                        if (aviso != null) aviso.estado("CANCEL");
                }
            }
            @Override public void onPurchaseUpdatesResponse(PurchaseUpdatesResponse r) {
                if (r.getRequestStatus() != PurchaseUpdatesResponse.RequestStatus.SUCCESSFUL) { if (aviso != null) aviso.estado("ERR"); return; }
                for (Receipt rc : r.getReceipts()) recibo(rc);
                if (r.hasMore()) PurchasingService.getPurchaseUpdates(false); else avisar();
            }
        });
        refrescar();
    }

    private static void recibo(Receipt rc) {
        if (rc == null || rc.isCanceled()) return;
        String sku = rc.getSku() == null ? "" : rc.getSku();
        if (rc.getProductType() == ProductType.ENTITLED && sku.startsWith(SKU_SIEMPRE)) perm = true;
        if (rc.getProductType() == ProductType.SUBSCRIPTION && sku.startsWith(SKU_MES)) mes = true;
        try { PurchasingService.notifyFulfillment(rc.getReceiptId(), FulfillmentResult.FULFILLED); } catch (Exception ignored) { }
    }

    private static void avisar() { if (aviso != null) aviso.estado(perm ? "P" : (mes ? "M" : "N")); }

    // al abrir y al volver a la app: Amazon dice qué tiene comprado este usuario
    static void refrescar() { perm = false; mes = false; try { PurchasingService.getPurchaseUpdates(true); } catch (Exception e) { if (aviso != null) aviso.estado("ERR"); } }

    static void comprar(String plan) {
        try { PurchasingService.purchase("P".equals(plan) ? SKU_SIEMPRE : SKU_MES_TERM); }
        catch (Exception e) { if (aviso != null) aviso.estado("CANCEL"); }
    }
}
