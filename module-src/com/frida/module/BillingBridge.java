package com.frida.module;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.ProductDetailsResponseListener;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.PurchasesUpdatedListener;
import com.android.billingclient.api.QueryProductDetailsParams;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs the whole trial-discovery / activation flow inside the target process.
 *
 * Listeners live here in Java instead of in the Frida script on purpose: the
 * BillingClient invokes them from its own executor thread ("PlayBillingLibr"),
 * and calling into a Frida-registered proxy from that thread segfaults the
 * process (see tombstone: art_quick_generic_jni_trampoline -> <unknown>).
 * A plain Java listener on the same thread is fine.
 *
 * All output goes to logcat tag "AutoTrial" in the format auto-trial.sh parses.
 */
public class BillingBridge implements BillingClientStateListener,
        ProductDetailsResponseListener, PurchasesUpdatedListener {

    private static final String TAG = "AutoTrial";

    private static final String[] PRODUCTS = {
            "g1.play.ai.pro",
            "g1.play.20tb",
            "g1.play.2tb.ai",
            "g1.2tb.ai.subs_variant",
            "g1.ai.pro",
            "g1.30tb",
            "g1.2tb.ai"
    };

    private static final Map<String, Integer> DUR = new HashMap<String, Integer>();
    private static final Map<String, String> ALIAS = new HashMap<String, String>();

    static {
        DUR.put("P1M", 1);
        DUR.put("P3M", 3);
        DUR.put("P6M", 6);
        DUR.put("P1Y", 12);
        ALIAS.put("1mo", "P1M");
        ALIAS.put("3mo", "P3M");
        ALIAS.put("6mo", "P6M");
        ALIAS.put("12mo", "P1Y");
    }

    private static final class Trial {
        final String product;
        final String offerId;
        final String duration;
        final int months;
        final ProductDetails details;
        final ProductDetails.SubscriptionOfferDetails offer;

        Trial(String product, String offerId, String duration, int months,
              ProductDetails details, ProductDetails.SubscriptionOfferDetails offer) {
            this.product = product;
            this.offerId = offerId;
            this.duration = duration;
            this.months = months;
            this.details = details;
            this.offer = offer;
        }
    }

    private final Activity activity;
    private final String mode;
    private final String target;
    private final String prefer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private BillingClient client;

    private BillingBridge(Activity activity, String mode, String target, String prefer) {
        this.activity = activity;
        this.mode = mode;
        this.target = target;
        this.prefer = prefer;
    }

    /** Entry point called from the Frida script. */
    public static void run(Activity activity, String mode, String target, String prefer) {
        new BillingBridge(activity, mode, target, prefer).start();
    }

    private static void log(String message) {
        Log.i(TAG, message);
    }

    private void start() {
        log("=== AUTO_TRIAL_START mode=" + mode + " target=" + target
                + " prefer=" + prefer + " ===");
        client = BillingClient.newBuilder(activity)
                .setListener(this)
                .enablePendingPurchases()
                .build();
        client.startConnection(this);
    }

    @Override
    public void onBillingSetupFinished(BillingResult result) {
        if (result.getResponseCode() != BillingClient.BillingResponseCode.OK) {
            log("=== CONNECT_FAILED code=" + result.getResponseCode() + " ===");
            return;
        }
        log("BillingClient connected");
        main.post(new Runnable() {
            @Override
            public void run() {
                queryProducts();
            }
        });
    }

    @Override
    public void onBillingServiceDisconnected() {
        Log.w(TAG, "BillingClient disconnected");
    }

    private void queryProducts() {
        List<QueryProductDetailsParams.Product> products =
                new ArrayList<QueryProductDetailsParams.Product>();
        for (String id : PRODUCTS) {
            products.add(QueryProductDetailsParams.Product.newBuilder()
                    .setProductId(id)
                    .setProductType(BillingClient.ProductType.SUBS)
                    .build());
        }
        QueryProductDetailsParams params = QueryProductDetailsParams.newBuilder()
                .setProductList(products)
                .build();
        client.queryProductDetailsAsync(params, this);
    }

    @Override
    public void onProductDetailsResponse(BillingResult result, List<ProductDetails> details) {
        if (details == null) {
            details = new ArrayList<ProductDetails>();
        }
        log("Products found: " + details.size());

        List<Trial> trials = new ArrayList<Trial>();
        for (ProductDetails pd : details) {
            String pid = pd.getProductId();
            log("");
            log("PRODUCT " + pid + " — " + pd.getTitle());

            List<ProductDetails.SubscriptionOfferDetails> offers =
                    pd.getSubscriptionOfferDetails();
            if (offers == null) {
                log("  (no offers)");
                continue;
            }

            for (int j = 0; j < offers.size(); j++) {
                ProductDetails.SubscriptionOfferDetails offer = offers.get(j);
                String offerId = offer.getOfferId();
                List<ProductDetails.PricingPhase> phases =
                        offer.getPricingPhases().getPricingPhaseList();

                StringBuilder tags = new StringBuilder();
                List<String> offerTags = offer.getOfferTags();
                for (int t = 0; t < offerTags.size(); t++) {
                    if (t > 0) {
                        tags.append(",");
                    }
                    tags.append(offerTags.get(t));
                }

                boolean hasTrial = false;
                String trialPeriod = "";
                for (int k = 0; k < phases.size(); k++) {
                    ProductDetails.PricingPhase phase = phases.get(k);
                    boolean free = phase.getPriceAmountMicros() == 0;
                    String period = phase.getBillingPeriod();
                    log("  [" + j + "] Phase" + k + ": " + phase.getFormattedPrice()
                            + " × " + period + " (" + phase.getBillingCycleCount() + " cycles)"
                            + (free ? " ★FREE★" : "")
                            + (k == 0 && offerId != null ? " id=" + offerId : "")
                            + (tags.length() > 0 && k == 0 ? " tags=[" + tags + "]" : ""));
                    if (k == 0 && free && phases.size() > 1) {
                        hasTrial = true;
                        trialPeriod = period;
                    }
                }

                if (hasTrial) {
                    Integer months = DUR.get(trialPeriod);
                    trials.add(new Trial(pid, offerId, trialPeriod,
                            months == null ? 0 : months, pd, offer));
                }
            }
        }

        log("");
        log("TRIALS_FOUND " + trials.size());
        for (Trial t : trials) {
            log("  TRIAL " + t.product + " / " + t.offerId + " — " + t.months + " months free");
        }

        if (trials.isEmpty() || "list".equals(mode)) {
            log("=== " + (trials.isEmpty() ? "NO_TRIALS" : "LIST_COMPLETE") + " ===");
            return;
        }

        Trial selected = select(trials);
        if (selected == null) {
            Log.e(TAG, "No trials for target=" + target);
            log("=== SELECT_FAILED ===");
            return;
        }

        log("SELECTED " + selected.product + " / " + selected.offerId
                + " (" + selected.months + " months)");
        log("Waiting for Activity...");
        launch(selected);
    }

    private Trial select(List<Trial> trials) {
        List<Trial> candidates = new ArrayList<Trial>();
        for (Trial t : trials) {
            if ("auto".equals(target) || t.product.equals(target)) {
                candidates.add(t);
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        if (!"longest".equals(prefer)) {
            String want = ALIAS.get(prefer);
            if (want == null) {
                want = prefer;
            }
            for (Trial t : candidates) {
                if (t.duration.equals(want)) {
                    return t;
                }
            }
            Log.w(TAG, prefer + " not found, using longest");
        }
        Trial best = candidates.get(0);
        for (Trial t : candidates) {
            if (t.months > best.months) {
                best = t;
            }
        }
        return best;
    }

    private void launch(final Trial trial) {
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    BillingFlowParams.ProductDetailsParams params =
                            BillingFlowParams.ProductDetailsParams.newBuilder()
                                    .setProductDetails(trial.details)
                                    .setOfferToken(trial.offer.getOfferToken())
                                    .build();
                    List<BillingFlowParams.ProductDetailsParams> list =
                            new ArrayList<BillingFlowParams.ProductDetailsParams>();
                    list.add(params);
                    BillingFlowParams flowParams = BillingFlowParams.newBuilder()
                            .setProductDetailsParamsList(list)
                            .build();
                    BillingResult result = client.launchBillingFlow(activity, flowParams);
                    log("BILLING_FLOW_LAUNCHED code=" + result.getResponseCode());
                } catch (Throwable t) {
                    log("=== LAUNCH_ERROR " + t + " ===");
                }
            }
        }, 1500);
    }

    @Override
    public void onPurchasesUpdated(BillingResult result, List<Purchase> purchases) {
        int code = result.getResponseCode();
        if (code == BillingClient.BillingResponseCode.OK && purchases != null) {
            for (Purchase p : purchases) {
                String s = p.toString();
                log("PURCHASE: " + (s.length() > 200 ? s.substring(0, 200) : s));
            }
            log("=== TRIAL_ACTIVATED ===");
        } else if (code == BillingClient.BillingResponseCode.USER_CANCELED) {
            log("=== USER_CANCELLED ===");
        } else if (code == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
            log("=== ITEM_ALREADY_OWNED ===");
        } else {
            log("=== PURCHASE_FAILED code=" + code
                    + " msg=" + result.getDebugMessage() + " ===");
        }
    }
}
