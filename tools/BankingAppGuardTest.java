// Host regression test for the banking-app classifier.
//
// The patcher is universal: every app can be patched. The guard only names
// the apps that protect themselves the hardest, so the test checks that the
// classification still works and that no refusal is left in it.
import com.yinetsu.studio.patch.BankingAppGuard;

public final class BankingAppGuardTest {
    private static int checks = 0;

    public static void main(String[] args) {
        protectedCase("com.bdo.mobile", "BDO Mobile Banking");
        protectedCase("com.metrobank.metrobankmobile", "Metrobank");
        protectedCase("com.globe.mobile.wallet.android", "GCash");
        protectedCase("com.maya.ph.android", "Maya");
        protectedCase("com.chase.sig", "Chase");
        protectedCase("com.paypal.android.p2pmobile", "PayPal");
        protectedCase("com.google.android.apps.walletnfcrel", "Wallet");
        protectedCase("com.opera.minipay", "MiniPay");
        protectedCase("com.fintech.life", "Fineasy");
        protectedCase("com.unknown.bank", "First Bank");
        protectedCase("com.unknown.app", "Example Mobile Banking");
        protectedCase("com.unknown.app", "BDO");
        protectedCase("com.unknown.app", "Cash App");
        protectedCase("com.regional.bank.mobile", "Regional Credit");
        protectedCase("com.newbank.wallet", "");

        allowedCase("com.valvesoftware.android.steam.community", "Steam");
        allowedCase("com.mojang.minecraftpe", "Minecraft");
        allowedCase("com.example.game", "Bank Simulator");
        allowedCase("com.example.shop", "Shopping");
        allowedCase("com.company.banknotes", "Banknotes");
        allowedCase("com.unknown.app", "Pixel Bank Tycoon");
        allowedCase("com.game.bank", "Bank Simulator");
        allowedCase("com.company.bankvault", "Vault");

        System.out.println("BANKING CLASSIFIER OK " + checks + "/" + checks);
    }

    private static void protectedCase(String packageName, String label) {
        checks++;
        if (!BankingAppGuard.isProtected(packageName, label)) {
            fail("expected protected: " + packageName + " / " + label);
        }
    }

    private static void allowedCase(String packageName, String label) {
        checks++;
        if (BankingAppGuard.isProtected(packageName, label)) {
            fail("expected allowed: " + packageName + " / " + label);
        }
    }

    private static void fail(String message) {
        System.err.println("BANKING CLASSIFIER FAILED: " + message);
        System.exit(1);
    }
}
