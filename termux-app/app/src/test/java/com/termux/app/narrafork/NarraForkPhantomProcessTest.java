package com.termux.app.narrafork;

import android.app.Activity;
import android.app.Application;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;

import com.termux.shared.android.FeatureFlagUtils.FeatureFlagValue;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = Build.VERSION_CODES.TIRAMISU, application = Application.class)
public class NarraForkPhantomProcessTest {

    @Test
    public void testParseFlagEnabled() {
        Assert.assertNull(NarraForkPhantomProcess.parseFlagEnabled(null));
        Assert.assertNull(NarraForkPhantomProcess.parseFlagEnabled(""));
        Assert.assertNull(NarraForkPhantomProcess.parseFlagEnabled("   "));

        Assert.assertEquals(Boolean.TRUE, NarraForkPhantomProcess.parseFlagEnabled("true"));
        Assert.assertEquals(Boolean.TRUE, NarraForkPhantomProcess.parseFlagEnabled("TRUE"));
        Assert.assertEquals(Boolean.TRUE, NarraForkPhantomProcess.parseFlagEnabled(" true "));
        Assert.assertEquals(Boolean.TRUE, NarraForkPhantomProcess.parseFlagEnabled("1"));

        Assert.assertEquals(Boolean.FALSE, NarraForkPhantomProcess.parseFlagEnabled("false"));
        Assert.assertEquals(Boolean.FALSE, NarraForkPhantomProcess.parseFlagEnabled("FALSE"));
        Assert.assertEquals(Boolean.FALSE, NarraForkPhantomProcess.parseFlagEnabled(" false "));
        Assert.assertEquals(Boolean.FALSE, NarraForkPhantomProcess.parseFlagEnabled("0"));
    }

    @Test
    public void testEvaluateStatusPreAndroid12() {
        Assert.assertEquals(
            NarraForkPhantomProcess.Status.NOT_APPLICABLE,
            NarraForkPhantomProcess.evaluateStatus(Build.VERSION_CODES.R, "true", "true", FeatureFlagValue.TRUE)
        );
    }

    @Test
    public void testEvaluateStatusPrecedence() {
        // Settings.Global 优先级最高
        Assert.assertEquals(
            NarraForkPhantomProcess.Status.DISABLED,
            NarraForkPhantomProcess.evaluateStatus(33, "false", "true", FeatureFlagValue.TRUE)
        );
        Assert.assertEquals(
            NarraForkPhantomProcess.Status.RESTRICTED,
            NarraForkPhantomProcess.evaluateStatus(33, "true", "false", FeatureFlagValue.FALSE)
        );

        // 其次 persist.sys.fflag.override.*
        Assert.assertEquals(
            NarraForkPhantomProcess.Status.DISABLED,
            NarraForkPhantomProcess.evaluateStatus(33, null, "false", FeatureFlagValue.TRUE)
        );
        Assert.assertEquals(
            NarraForkPhantomProcess.Status.RESTRICTED,
            NarraForkPhantomProcess.evaluateStatus(33, "", "true", FeatureFlagValue.FALSE)
        );

        // 再次 framework 反射值；未知/不支持时按受限处理
        Assert.assertEquals(
            NarraForkPhantomProcess.Status.DISABLED,
            NarraForkPhantomProcess.evaluateStatus(33, null, null, FeatureFlagValue.FALSE)
        );
        Assert.assertEquals(
            NarraForkPhantomProcess.Status.RESTRICTED,
            NarraForkPhantomProcess.evaluateStatus(33, null, null, FeatureFlagValue.TRUE)
        );
        Assert.assertEquals(
            NarraForkPhantomProcess.Status.RESTRICTED,
            NarraForkPhantomProcess.evaluateStatus(33, null, null, FeatureFlagValue.UNKNOWN)
        );
        Assert.assertEquals(
            NarraForkPhantomProcess.Status.RESTRICTED,
            NarraForkPhantomProcess.evaluateStatus(33, null, null, FeatureFlagValue.UNSUPPORTED)
        );
    }

    @Test
    public void testHasDeveloperOptionsSwitch() {
        Assert.assertFalse(NarraForkPhantomProcess.hasDeveloperOptionsSwitch(31));
        Assert.assertFalse(NarraForkPhantomProcess.hasDeveloperOptionsSwitch(32));
        Assert.assertTrue(NarraForkPhantomProcess.hasDeveloperOptionsSwitch(33));
        Assert.assertTrue(NarraForkPhantomProcess.hasDeveloperOptionsSwitch(34));
        Assert.assertTrue(NarraForkPhantomProcess.hasDeveloperOptionsSwitch(36));
    }

    @Test
    public void testBuildDisableChildProcessRestrictionIntent() {
        Activity activity = Robolectric.buildActivity(Activity.class).get();
        Intent fromActivity = NarraForkPhantomProcess.buildDisableChildProcessRestrictionIntent(activity);
        assertHighlightedDevOptionsIntent(fromActivity);
        Assert.assertEquals(0, fromActivity.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK);

        Context wrappedActivity = new ContextWrapper(activity);
        Intent fromWrapped = NarraForkPhantomProcess.buildDisableChildProcessRestrictionIntent(wrappedActivity);
        assertHighlightedDevOptionsIntent(fromWrapped);
        Assert.assertEquals(0, fromWrapped.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK);

        Application app = RuntimeEnvironment.getApplication();
        Intent fromApp = NarraForkPhantomProcess.buildDisableChildProcessRestrictionIntent(app);
        assertHighlightedDevOptionsIntent(fromApp);
        Assert.assertNotEquals(0, fromApp.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    @Test
    public void testOpenDisableChildProcessRestriction_directHighlightedJump() {
        Activity activity = Robolectric.buildActivity(Activity.class).get();
        NarraForkPhantomProcess.JumpResult result =
            NarraForkPhantomProcess.openDisableChildProcessRestriction(activity);

        Assert.assertEquals(NarraForkPhantomProcess.JumpResult.OPENED_DEV_OPTIONS_HIGHLIGHTED, result);
        Intent launched = Shadows.shadowOf(activity).getNextStartedActivity();
        Assert.assertNotNull(launched);
        assertHighlightedDevOptionsIntent(launched);
        Assert.assertEquals(0, launched.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    @Test
    public void testOpenDisableChildProcessRestriction_fallbacks() {
        Activity base = Robolectric.buildActivity(Activity.class).get();

        // 第 1 次失败 → 回落到无参数开发者选项
        FailingStartContext failOnce = new FailingStartContext(base, 1);
        Assert.assertEquals(
            NarraForkPhantomProcess.JumpResult.OPENED_DEV_OPTIONS,
            NarraForkPhantomProcess.openDisableChildProcessRestriction(failOnce)
        );
        Assert.assertEquals(2, failOnce.attempted.size());
        Assert.assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, failOnce.attempted.get(1).getAction());
        Assert.assertNull(failOnce.attempted.get(1).getBundleExtra(NarraForkPhantomProcess.EXTRA_SHOW_FRAGMENT_ARGUMENTS));

        // 前 2 次失败 → 回落到「关于手机」
        FailingStartContext failTwice = new FailingStartContext(base, 2);
        Assert.assertEquals(
            NarraForkPhantomProcess.JumpResult.OPENED_DEVICE_INFO,
            NarraForkPhantomProcess.openDisableChildProcessRestriction(failTwice)
        );
        Assert.assertEquals(3, failTwice.attempted.size());
        Assert.assertEquals(Settings.ACTION_DEVICE_INFO_SETTINGS, failTwice.attempted.get(2).getAction());

        // 前 3 次失败 → 回落到系统设置首页
        FailingStartContext failThrice = new FailingStartContext(base, 3);
        Assert.assertEquals(
            NarraForkPhantomProcess.JumpResult.OPENED_SETTINGS,
            NarraForkPhantomProcess.openDisableChildProcessRestriction(failThrice)
        );
        Assert.assertEquals(4, failThrice.attempted.size());
        Assert.assertEquals(Settings.ACTION_SETTINGS, failThrice.attempted.get(3).getAction());

        // 全部失败 → FAILED
        FailingStartContext failAll = new FailingStartContext(base, 10);
        Assert.assertEquals(
            NarraForkPhantomProcess.JumpResult.FAILED,
            NarraForkPhantomProcess.openDisableChildProcessRestriction(failAll)
        );
    }

    @Test
    public void testGetStatusAndDeveloperOptionsViaSettingsGlobal() {
        Application app = RuntimeEnvironment.getApplication();

        Assert.assertFalse(NarraForkPhantomProcess.isDeveloperOptionsEnabled(app));
        Settings.Global.putInt(app.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1);
        Assert.assertTrue(NarraForkPhantomProcess.isDeveloperOptionsEnabled(app));

        Settings.Global.putString(app.getContentResolver(), NarraForkPhantomProcess.FLAG_MONITOR_PHANTOM_PROCS, "false");
        Assert.assertEquals(NarraForkPhantomProcess.Status.DISABLED, NarraForkPhantomProcess.getStatus(app));

        Settings.Global.putString(app.getContentResolver(), NarraForkPhantomProcess.FLAG_MONITOR_PHANTOM_PROCS, "true");
        Assert.assertEquals(NarraForkPhantomProcess.Status.RESTRICTED, NarraForkPhantomProcess.getStatus(app));
    }

    @Test
    @Config(sdk = Build.VERSION_CODES.R, application = Application.class)
    public void testGetStatusPreAndroid12ViaRobolectric() {
        Application app = RuntimeEnvironment.getApplication();
        Assert.assertEquals(NarraForkPhantomProcess.Status.NOT_APPLICABLE, NarraForkPhantomProcess.getStatus(app));
    }

    @Test
    public void testLaunchPromptDismissedPreference() {
        Application app = RuntimeEnvironment.getApplication();
        Assert.assertFalse(NarraForkPhantomProcess.isLaunchPromptDismissed(app));
        NarraForkPhantomProcess.setLaunchPromptDismissed(app, true);
        Assert.assertTrue(NarraForkPhantomProcess.isLaunchPromptDismissed(app));
        NarraForkPhantomProcess.setLaunchPromptDismissed(app, false);
        Assert.assertFalse(NarraForkPhantomProcess.isLaunchPromptDismissed(app));
    }

    private static void assertHighlightedDevOptionsIntent(Intent intent) {
        Assert.assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, intent.getAction());
        Assert.assertEquals(
            NarraForkPhantomProcess.PREF_KEY_DISABLE_PHANTOM_PROCESS_MONITOR,
            intent.getStringExtra(NarraForkPhantomProcess.EXTRA_FRAGMENT_ARG_KEY)
        );
        Bundle args = intent.getBundleExtra(NarraForkPhantomProcess.EXTRA_SHOW_FRAGMENT_ARGUMENTS);
        Assert.assertNotNull(args);
        Assert.assertEquals(
            NarraForkPhantomProcess.PREF_KEY_DISABLE_PHANTOM_PROCESS_MONITOR,
            args.getString(NarraForkPhantomProcess.EXTRA_FRAGMENT_ARG_KEY)
        );
    }

    private static final class FailingStartContext extends ContextWrapper {
        private final int failCount;
        final List<Intent> attempted = new ArrayList<>();

        FailingStartContext(Context base, int failCount) {
            super(base);
            this.failCount = failCount;
        }

        @Override
        public void startActivity(Intent intent) {
            attempted.add(intent);
            if (attempted.size() <= failCount) {
                throw new ActivityNotFoundException("simulated failure #" + attempted.size());
            }
        }
    }
}
