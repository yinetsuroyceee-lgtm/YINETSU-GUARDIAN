// Host regression test for the ad removal of the patcher.
//
// The REMOVE ADS option has to take the ad entry points out of the target
// without touching the code of the app itself. The test uses real smali
// fixtures: a Google Mobile Ads class, an AppLovin class, a class of the app
// that only LOOKS like an ad class and a class with a load that answers a
// callback (that one has to stay, or the app would wait for an answer that
// never comes).
//
// The runner script assembles the rewritten tree with the real smali tool, so
// the output is proven to be valid smali and not only valid looking text.
import com.yinetsu.studio.patch.AdConfigWriter;
import com.yinetsu.studio.patch.AdStripper;
import com.yinetsu.studio.patch.SmaliPass;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class AdStripperTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File work = new File(args.length > 0 ? args[0] : ".");

        // 1. The Google Mobile Ads class: the load of the banner and the show
        //    of the interstitial are taken out.
        File tree = new File(work, "smali");
        File adView = new File(tree, "com/google/android/gms/ads/AdView.smali");
        write(adView, "" +
                ".class public Lcom/google/android/gms/ads/AdView;\n" +
                ".super Landroid/view/View;\n" +
                "\n" +
                ".method public loadAd(Lcom/google/android/gms/ads/AdRequest;)V\n" +
                "    .registers 3\n" +
                "    invoke-virtual {p0, p1}, Landroid/view/View;->invalidate()V\n" +
                "    return-void\n" +
                ".end method\n" +
                "\n" +
                ".method public getAdSize()Landroid/util/DisplayMetrics;\n" +
                "    .registers 2\n" +
                "    const/4 v0, 0x0\n" +
                "    return-object v0\n" +
                ".end method\n");

        File interstitial = new File(tree, "com/google/android/gms/ads/interstitial/InterstitialAd.smali");
        write(interstitial, "" +
                ".class public final Lcom/google/android/gms/ads/interstitial/InterstitialAd;\n" +
                ".super Ljava/lang/Object;\n" +
                "\n" +
                ".method public show(Landroid/app/Activity;)V\n" +
                "    .registers 3\n" +
                "    invoke-virtual {p0, p1}, Landroid/app/Activity;->finish()V\n" +
                "    return-void\n" +
                ".end method\n" +
                "\n" +
                ".method public load(Lcom/google/android/gms/ads/AdRequest;Lcom/google/android/gms/ads/OnAdLoadedListener;)V\n" +
                "    .registers 4\n" +
                "    invoke-interface {p0, p1, p2}, Lcom/google/android/gms/ads/OnAdLoadedListener;->onAdLoaded()V\n" +
                "    return-void\n" +
                ".end method\n");

        File applovin = new File(tree, "com/applovin/adview/AppLovinAdView.smali");
        write(applovin, "" +
                ".class public Lcom/applovin/adview/AppLovinAdView;\n" +
                ".super Ljava/lang/Object;\n" +
                "\n" +
                ".method public setAdUnitId(Ljava/lang/String;)V\n" +
                "    .registers 2\n" +
                "    return-void\n" +
                ".end method\n");

        File ownClass = new File(tree, "com/example/MyAdSlot.smali");
        write(ownClass, "" +
                ".class public Lcom/example/MyAdSlot;\n" +
                ".super Ljava/lang/Object;\n" +
                "\n" +
                ".method public loadAd(Ljava/lang/String;)V\n" +
                "    .registers 2\n" +
                "    invoke-virtual {p0, p1}, Ljava/lang/String;->length()I\n" +
                "    return-void\n" +
                ".end method\n");

        File pangle = new File(tree, "com/bytedance/sdk/openadsdk/TTAdSdk.smali");
        write(pangle, "" +
                ".class public Lcom/bytedance/sdk/openadsdk/TTAdSdk;\n" +
                ".super Ljava/lang/Object;\n" +
                "\n" +
                ".method public showAd(Landroid/content/Context;Lcom/bytedance/sdk/openadsdk/AdListener;)V\n" +
                "    .registers 4\n" +
                "    invoke-static {p0}, Lcom/bytedance/sdk/openadsdk/AdLogger;->log()V\n" +
                "    return-void\n" +
                ".end method\n");

        // 1b. The NEW Google Mobile Ads SDK: its public classes keep their
        //     names, but the classes that really show the ad live in the
        //     namespace the shrinker moved them into. A game that ships the
        //     new SDK showed its ads because neither half was covered.
        File newInterstitial = new File(tree,
                "com/google/android/libraries/ads/mobile/sdk/interstitial/InterstitialAd.smali");
        write(newInterstitial, "" +
                ".class public abstract Lcom/google/android/libraries/ads/mobile/sdk/interstitial/InterstitialAd;\n" +
                ".super Ljava/lang/Object;\n" +
                "\n" +
                ".method public static load(Lcom/google/android/libraries/ads/mobile/sdk/common/AdRequest;Lcom/google/android/libraries/ads/mobile/sdk/common/AdLoadCallback;)V\n" +
                "    .registers 3\n" +
                "    invoke-static {p0, p1, p2}, Lcom/google/android/libraries/ads/mobile/sdk/common/AdLogger;->log()V\n" +
                "    return-void\n" +
                ".end method\n");

        File relocatedImpl = new File(tree, "ads_mobile_sdk/or1.smali");
        write(relocatedImpl, "" +
                ".class public final Lads_mobile_sdk/or1;\n" +
                ".super Ljava/lang/Object;\n" +
                ".implements Lcom/google/android/libraries/ads/mobile/sdk/interstitial/InterstitialAd;\n" +
                "\n" +
                ".method public show(Landroid/app/Activity;)V\n" +
                "    .registers 3\n" +
                "    invoke-virtual {p0, p1}, Landroid/app/Activity;->finish()V\n" +
                "    return-void\n" +
                ".end method\n");

        // The Unity Ads of a modern build: the facade is gone and the
        // implementation is the entry point.
        File unityAds = new File(tree, "com/unity3d/services/ads/UnityAdsImplementation.smali");
        write(unityAds, "" +
                ".class public final Lcom/unity3d/services/ads/UnityAdsImplementation;\n" +
                ".super Ljava/lang/Object;\n" +
                "\n" +
                ".method public show(Landroid/app/Activity;Ljava/lang/String;)V\n" +
                "    .registers 4\n" +
                "    invoke-virtual {p0, p1, p2}, Lcom/unity3d/ads/UnityAdsLogger;->log()V\n" +
                "    return-void\n" +
                ".end method\n");

        // 2. The single pass of the engine does the ad rewrite.
        List<File> dirs = new ArrayList<>();
        dirs.add(tree);
        SmaliPass.Result pass = SmaliPass.apply(dirs, false, true);
        check("the pass read every file", pass.filesRead == 8);
        // Six entry points go out: the banner load, the interstitial show, the
        // applovin unit, the relocated SDK, the unity ads implementation and
        // the pangle show. The load of the new SDK answers a callback, so it
        // stays and the class is not written.
        check("the ad entry points were taken out", pass.ads.methods >= 6);
        check("the files that changed were written back", pass.filesWritten == 6);

        // 3. The banner load of the Google class is gone.
        String adViewText = read(adView);
        check("the banner load is neutralized",
                !adViewText.contains("invalidate") && adViewText.contains("return-void"));
        // The frame of the neutralized method follows its descriptor: the
        // "this" pointer and the request are the incoming registers.
        check("the neutralized method keeps a valid register count",
                adViewText.contains(".registers 2"));

        // 4. The show of the interstitial is gone, the load with the callback
        //    stays: the app waits for that answer.
        String interstitialText = read(interstitial);
        check("the interstitial show is neutralized", !interstitialText.contains("Activity;->finish()V"));
        check("the load with the callback stays",
                interstitialText.contains("OnAdLoadedListener;->onAdLoaded()V"));

        // 5. The class of the app that only looks like an ad class is untouched.
        String ownText = read(ownClass);
        check("the class of the app is untouched", ownText.contains("String;->length()I"));

        // 6. The prefix rule works: a relocated SDK is found by its package.
        String pangleText = read(pangle);
        // The signature stays (the app still calls the method), only the body
        // is taken out.
        check("the relocated ad SDK is neutralized",
                pangleText.contains("return-void") && !pangleText.contains("AdLogger;->log()V")
                        && pangleText.contains("AdListener;"));

        // 7. The AppLovin class is neutralized too.
        check("the applovin class is neutralized", read(applovin).contains("return-void"));

        // 7b. The NEW Google Mobile Ads SDK: the load that answers a callback
        //     stays, but the show of the class that really puts the ad on the
        //     screen is gone. Without this the ads of a modern game were
        //     never taken out.
        String newInterstitialText = read(newInterstitial);
        check("the load of the new SDK with the callback stays",
                newInterstitialText.contains("AdLoadCallback;")
                        && newInterstitialText.contains("AdLogger;->log()V"));
        String relocatedText = read(relocatedImpl);
        check("the show of the relocated new SDK is neutralized",
                !relocatedText.contains("Activity;->finish()V")
                        && relocatedText.contains("return-void"));
        check("the signature of the relocated class stays",
                relocatedText.contains("show(Landroid/app/Activity;)V"));

        // 7c. The Unity Ads of a modern build: the implementation is the
        //     entry point, so its show is gone.
        String unityText = read(unityAds);
        check("the unity ads implementation is neutralized",
                !unityText.contains("UnityAdsLogger;->log()V")
                        && unityText.contains("return-void"));

        // 8. The ad switch of the target is written into the payload.
        File payload = new File(work, "payload/com/yinetsu");
        payload.mkdirs();
        File inject = new File(payload, "inject");
        inject.mkdirs();
        File config = AdConfigWriter.write(payload, true);
        check("the ad switch was written", config != null && config.isFile());
        String configText = read(config);
        check("the ad switch is on", configText.contains("const/4 v0, 0x1"));
        File offConfig = AdConfigWriter.write(payload, false);
        check("the ad switch can be off", read(offConfig).contains("const/4 v0, 0x0"));

        // 9. The scanner knows the ad SDKs.
        check("the scanner finds the google ads classes",
                AdStripper.isAdSdkClass("Lcom/google/android/gms/ads/AdView;"));
        check("the scanner finds the relocated ad SDKs",
                AdStripper.isAdSdkClass("Lcom/bytedance/sdk/openadsdk/TTAdSdk;"));
        check("the scanner leaves the app alone",
                !AdStripper.isAdSdkClass("Lcom/example/MyAdSlot;"));

        // 10. The pass with the ads switched off changes nothing.
        File tree2 = new File(work, "smali-off");
        File plain = new File(tree2, "com/google/android/gms/ads/AdView.smali");
        write(plain, "" +
                ".class public Lcom/google/android/gms/ads/AdView;\n" +
                ".super Landroid/view/View;\n" +
                "\n" +
                ".method public loadAd(Lcom/google/android/gms/ads/AdRequest;)V\n" +
                "    .registers 3\n" +
                "    invoke-virtual {p0, p1}, Landroid/view/View;->invalidate()V\n" +
                "    return-void\n" +
                ".end method\n");
        List<File> dirs2 = new ArrayList<>();
        dirs2.add(tree2);
        SmaliPass.Result off = SmaliPass.apply(dirs2, false, false);
        check("the ads stay when the option is off", off.ads.methods == 0);
        check("the file was not written", off.filesWritten == 0);
        check("the file still carries the load", read(plain).contains("invalidate"));

        // 11. The rewritten tree is written out for the assembler of the runner.
        File out = new File(work, "assembled-src");
        copyTree(tree, out);

        System.out.println("AD STRIPPER OK " + (checks - failures) + "/" + checks);
        if (failures > 0) System.exit(1);
    }

    private static void copyTree(File from, File to) throws Exception {
        File[] children = from.listFiles();
        if (children == null) return;
        for (File child : children) {
            File target = new File(to, child.getName());
            if (child.isDirectory()) {
                target.mkdirs();
                copyTree(child, target);
            } else {
                Files.copy(child.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.err.println("AD STRIPPER FAILED: " + what);
        }
    }

    private static void write(File file, String text) throws Exception {
        file.getParentFile().mkdirs();
        OutputStream output = new FileOutputStream(file);
        try {
            output.write(text.getBytes("UTF-8"));
        } finally {
            output.close();
        }
    }

    private static String read(File file) throws Exception {
        byte[] data = Files.readAllBytes(file.toPath());
        return new String(data, "UTF-8");
    }
}
