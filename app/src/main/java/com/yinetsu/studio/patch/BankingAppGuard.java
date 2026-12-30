package com.yinetsu.studio.patch;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Classifier for banking and financial apps.
 *
 * <p>This is a hard safety boundary: recognized banking and financial apps
 * must be rejected before any patch or payload-update path begins. Android
 * does not expose a universal "banking app" classification, so detection
 * combines known package IDs with conservative package-name and app-label
 * heuristics. No offline classifier can guarantee complete worldwide coverage.</p>
 *
 * <p>Android has no "banking" flag, so the classification is made locally
 * from two stable facts: the package identity and the user-visible app name.</p>
 *
 * <p>This class has no Android dependencies on purpose: the same decision logic
 * runs in the app and in the host regression test.</p>
 */
public final class BankingAppGuard {

    /**
     * Known package identities.
     *
     * The Philippine set is the primary target, but the boundary is global:
     * a banking app installed from another region must be protected too.
     * Exact identities avoid false positives in games whose names merely
     * contain words such as "bank" or "cash".
     */
    private static final Set<String> PROTECTED_PACKAGES = immutableSet(
            // Philippines — universal and commercial banks.
            "com.bdo.mobile",
            "com.bdo.bdoonline",
            "com.bdoexpress.android",
            "com.bpi.bmobile",
            "com.metrobank.metrobankmobile",
            "com.unionbank.ph",
            "com.unionbank.ph.android",
            "com.rcbc.bank",
            "com.rcbc.bmobile",
            "com.ph.banksecurity",
            "com.eastwestbanking.mobile",
            "com.chinabankph",
            "com.pnbmobile",
            "com.webank.ph",
            "com.robinsonsbank.ph",
            "com.psbank.ph",
            "com.bocom.ph",
            "com.bankofcommerce.ph",
            "com.landbank.ph",
            "com.seabank.mobile",
            "com.aimfinity.ph",
            // Philippines — wallets and money transfer.
            "com.globe.mobile.wallet.android",
            "com.google.android.apps.walletnfcrel",
            "com.opera.minipay",
            "com.fintech.life",
            "com.maya.ph.android",
            "com.maya.paymaya",
            "com.tonik",
            "com.soml.ph",
            "com.aja.mobile",
            "com.pesalink.android",
            "com.bpi.bpipay",
            // United States and Canada.
            "com.chase.sig",
            "com.infonow.bofa",
            "com.wf.wellsfargomobile",
            "com.citi.citimobile",
            "com.usaarmy.woer",
            "com.capitalone.mobile",
            "com.pnc.android.pncapp",
            "com.td.ca",
            "com.bmo",
            "com.ally.bank",
            "com.sofi.mobile",
            "com.discover.mobilebank",
            "com.synchronybank",
            "com.squareup.cash",
            "com.paypal.android.p2pmobile",
            "com.venmo",
            "com.zelle.android",
            "com.chime.android",
            "com.rbc.mobile",
            "com.td.canada",
            "com.scotiabank",
            "com.cibc",
            "com.vancity",
            // United Kingdom, Europe and Australia.
            "com.barclays.android.android",
            "com.hsbc.hsbc.android",
            "com.lloydsbank.android",
            "com.natwest",
            "com.santanderuk",
            "com.starlingbank.android",
            "com.monzo.android",
            "com.revolut.revolut",
            "com.n26.mobile",
            "com.wise.android",
            "com.au.com.commbank",
            "com.au.com.anz",
            "com.au.com.westpac",
            "com.nab.au",
            "com.bendigo.bendigobank",
            // South Asia, Southeast Asia and the Middle East.
            "com.icici.banking",
            "com.hdfc.bank",
            "com.sbi.lending.sbiuniversal",
            "com.axis.mobile",
            "com.kotak.kotakbank",
            "com.idfcfirstbank.mobile",
            "com.paytm",
            "com.phonepe",
            "com.samba.mobile",
            "com.riyadbank.mobile",
            "com.banksaudi",
            // Latin America.
            "com.itau.mobile",
            "com.nu.production",
            "com.bancobrasil.mobile",
            "com.bradesco.mobile"
    );

    /**
     * Package prefixes for banking families that ship several regional builds.
     * A prefix is only used for a bank-owned namespace, never for a generic
     * "bank" or "wallet" word.
     */
    private static final String[] PROTECTED_PACKAGE_PREFIXES = {
            "com.bdo.",
            "com.bpi.",
            "com.metrobank.",
            "com.unionbank.",
            "com.rcbc.",
            "com.eastwestbanking.",
            "com.webank.ph",
            "com.robinsonsbank.",
            "com.psbank.",
            "com.bocom.",
            "com.seabank.",
            "com.globe.mobile.wallet.",
            "com.maya.ph.",
            "com.maya.paymaya",
            "com.tonik.",
            "com.pesalink.",
            "com.bankofamerica.",
            "com.wellsfargo.",
            "com.chase.",
            "com.paypal.",
            "com.revolut.",
            "com.monzo.",
            "com.wise.",
            "com.samba.",
            "com.riyadbank."
    };

    /** Exact user-visible names of known banking and financial apps. */
    private static final Set<String> PROTECTED_LABELS = immutableSet(
            // Philippines.
            "bdo", "bdo mobile banking", "bdo online banking",
            "bpi", "bpi mobile banking", "bpipay",
            "metrobank", "unionbank", "union bank", "rcbc",
            "security bank", "eastwest", "eastwest bank", "china bank",
            "philippine national bank", "pnb", "webank", "robinsons bank",
            "psbank", "bank of commerce", "land bank", "seabank",
            "gcash", "google wallet", "minipay", "fineasy",
            "maya", "tonik", "coins.ph", "aja", "pesalink",
            // United States and Canada.
            "chase", "bank of america", "wells fargo", "citi", "citi mobile",
            "usaa", "capital one", "pnc bank", "pnc mobile", "td bank",
            "bmo", "bmo mobile banking", "ally bank", "sofi", "discover bank",
            "synchrony bank", "cash app", "paypal", "venmo", "zelle", "chime",
            "rbc", "scotiabank", "cibc", "vancity",
            // United Kingdom, Europe and Australia.
            "barclays", "hsbc uk", "lloyds bank", "natwest", "santander uk",
            "starling", "starling bank", "monzo", "revolut", "n26", "wise",
            "commbank", "anz", "westpac", "nab", "bendigo bank",
            // South Asia, Southeast Asia, Middle East and Latin America.
            "icici bank", "hdfc bank", "sbi", "axis bank", "kotak",
            "paytm", "phonepe", "samba", "riyadbank", "alrajhi bank",
            "itau", "itaú unibanco", "nubank", "banco do brasil", "bradesco"
    );

    /** Generic labels that identify a bank or financial application. */
    private static final String[] BANKING_LABEL_MARKERS = {
            "bank", "banking", "netbanking", "wallet", "digital wallet",
            "mobile money", "money transfer", "credit union", "microfinance",
            "financial services", "financial account", "payment service",
            "payment app", "investment account", "brokerage"
    };

    /**
     * Gaming labels that contain financial words but are not bank clients.
     * They keep the generic heuristics from blocking games about banks,
     * casinos or money.
     */
    private static final String[] NON_BANKING_LABEL_MARKERS = {
            "game", "games", "gaming", "simulator", "simulation", "tycoon",
            "sandbox", "idle", "clicker", "adventure", "casino", "poker", "banknotes",
            "robber", "manager", "pixel", "clicker", "rpg", "fps", "mmorpg"
    };

    private BankingAppGuard() {
    }

    /**
     * True when the package/app-name pair belongs to a protected financial app.
     */
    public static boolean isProtected(String packageName, String appLabel) {
        final String pkg = normalize(packageName);
        final String label = normalize(appLabel);
        if (pkg.length() == 0 && label.length() == 0) return false;

        if (PROTECTED_PACKAGES.contains(pkg)) return true;
        for (String prefix : PROTECTED_PACKAGE_PREFIXES) {
            if (pkg.startsWith(prefix)) return true;
        }

        if (label.length() == 0) return packageLooksFinancial(pkg);
        if (PROTECTED_LABELS.contains(label)) return true;
        // Avoid blocking games whose title happens to contain a financial word.
        if (containsNonBankingMarker(label)) return false;
        for (String marker : BANKING_LABEL_MARKERS) {
            if (label.contains(marker)) return true;
        }

        // A newly published regional bank often has no entry in the local
        // catalog yet. Its package namespace still carries the banking or
        // wallet role, so it is protected by default when the visible label
        // does not clearly identify a game.
        if (packageLooksFinancial(pkg)) return true;

        // "First Bank", "Example Bank" and similar labels are banking clients.
        // A one-word game named exactly "Bank" is left alone because it has no
        // reliable banking signal.
        if (label.endsWith(" bank") && label.length() > " bank".length()) return true;
        if (label.startsWith("bank of ") && label.length() > "bank of ".length()) return true;
        return false;
    }

    /** True when the package namespace carries an explicit finance role. */
    private static boolean packageLooksFinancial(String packageName) {
        if (packageName == null || packageName.length() == 0) return false;
        return packageName.contains(".bank.")
                || packageName.contains(".banking.")
                || packageName.contains(".wallet.")
                || packageName.contains(".finance.")
                || packageName.contains(".financial.")
                || packageName.contains(".creditunion.")
                || packageName.contains(".microfinance.")
                || packageName.endsWith(".bank")
                || packageName.endsWith(".banking")
                || packageName.endsWith(".wallet")
                || packageName.endsWith(".finance")
                || packageName.endsWith(".financial")
                || packageName.endsWith(".creditunion")
                || packageName.endsWith(".microfinance")
                || packageName.contains("mobilebank")
                || packageName.contains("netbanking")
                || packageName.contains("digitalbank");
    }

    private static boolean containsNonBankingMarker(String label) {
        for (String marker : NON_BANKING_LABEL_MARKERS) {
            if (label.contains(marker)) return true;
        }
        return false;
    }

    private static String normalize(String value) {
        if (value == null) return "";
        String result = value.trim().toLowerCase(Locale.US);
        result = result.replace('\u00a0', ' ');
        while (result.contains("  ")) {
            result = result.replace("  ", " ");
        }
        return result;
    }

    private static Set<String> immutableSet(String... values) {
        return Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(values)));
    }
}
