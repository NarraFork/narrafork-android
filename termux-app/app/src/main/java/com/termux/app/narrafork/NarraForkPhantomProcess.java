package com.termux.app.narrafork;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.android.FeatureFlagUtils;
import com.termux.shared.android.PhantomProcessUtils;
import com.termux.shared.logger.Logger;

import java.lang.reflect.Method;

/**
 * Android 12+ 子进程数量限制（Phantom Process Killer）检测与设置页跳转工具。
 *
 * 背景：Android 12（API 31）起系统默认全局限制后台虚幻子进程数（通常为 32），超出后会直接向
 * proot / NarraFork 子进程发送 SIGKILL（Signal 9）。Android 13/14+ 在「开发者选项」中提供了
 * 「停用子进程限制（Disable child process restrictions）」开关，关闭监控后即可避免误杀。
 *
 * 跳转定位机制（与 AOSP SettingsActivity / SettingsPreferenceFragment 源码一致）：
 *   - Action: {@link Settings#ACTION_APPLICATION_DEVELOPMENT_SETTINGS}
 *   - Extra Bundle {@code :settings:show_fragment_args} 中放入
 *     {@code :settings:fragment_args_key = "disable_phantom_process_monitor"}
 *   - 同时在顶层 Intent 放入 {@code :settings:fragment_args_key}，兼容 Android 15/16+ Catalyst
 *     Settings 与部分 OEM 定制系统（OneUI / ColorOS / HyperOS 等）。
 *   Settings 打开开发者选项后会自动滚动到该项并短暂高亮，方便用户直接打开开关。
 */
public final class NarraForkPhantomProcess {

    private static final String LOG_TAG = "NarraForkPhantomProcess";

    /** AOSP res/xml/development_settings.xml 中「停用子进程限制」的 Preference key。 */
    public static final String PREF_KEY_DISABLE_PHANTOM_PROCESS_MONITOR = "disable_phantom_process_monitor";

    /** AOSP SettingsActivity.EXTRA_SHOW_FRAGMENT_ARGUMENTS。 */
    public static final String EXTRA_SHOW_FRAGMENT_ARGUMENTS = ":settings:show_fragment_args";

    /** AOSP SettingsActivity.EXTRA_FRAGMENT_ARG_KEY。 */
    public static final String EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key";

    /** Android 监控虚幻进程的 feature flag 名称（false 表示已停用限制）。 */
    public static final String FLAG_MONITOR_PHANTOM_PROCS =
        PhantomProcessUtils.FEATURE_FLAG_SETTINGS_ENABLE_MONITOR_PHANTOM_PROCS;

    private static final String PROP_FLAG_OVERRIDE = "persist.sys.fflag.override." + FLAG_MONITOR_PHANTOM_PROCS;

    /** Android 12 / 12L 或无开关 ROM 的 ADB 解除命令。 */
    public static final String ADB_COMMANDS =
        "adb shell device_config set_sync_disabled_for_tests persistent\n"
            + "adb shell device_config put activity_manager max_phantom_processes 2147483647\n"
            + "adb shell settings put global settings_enable_monitor_phantom_procs false";

    private static final String PREFS = "narrafork_box";
    private static final String KEY_PROMPT_DISMISSED = "phantom_prompt_dismissed";

    /** 开发者选项原生提供「停用子进程限制」开关的最低 API 级别（Android 14 标准，部分 13 已合入）。 */
    private static final int FIRST_API_WITH_DEV_SWITCH = 33;

    public enum Status {
        /** Android < 12：系统不存在子进程数量限制。 */
        NOT_APPLICABLE,
        /** 已确认关闭子进程监控限制。 */
        DISABLED,
        /** 限制处于开启状态（或当前 ROM 无法确认已关闭）。 */
        RESTRICTED
    }

    public enum JumpResult {
        /** 已跳入开发者选项并附带目标选项定位/高亮参数。 */
        OPENED_DEV_OPTIONS_HIGHLIGHTED,
        /** 附带参数跳转失败，已回落打开开发者选项首页。 */
        OPENED_DEV_OPTIONS,
        /** 开发者选项无法直接打开，已回落打开「关于手机」。 */
        OPENED_DEVICE_INFO,
        /** 已回落打开系统设置首页。 */
        OPENED_SETTINGS,
        /** 所有设置入口均无法打开。 */
        FAILED
    }

    private NarraForkPhantomProcess() {}

    /** 检测当前设备的子进程限制状态。 */
    @NonNull
    public static Status getStatus(@NonNull Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return Status.NOT_APPLICABLE;
        }

        String globalVal = null;
        try {
            globalVal = Settings.Global.getString(context.getContentResolver(), FLAG_MONITOR_PHANTOM_PROCS);
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "读取 Settings.Global 失败: " + e.getMessage());
        }
        if (parseFlagEnabled(globalVal) != null) {
            return evaluateStatus(Build.VERSION.SDK_INT, globalVal, null, FeatureFlagUtils.FeatureFlagValue.UNKNOWN);
        }

        String propVal = readSystemProperty(PROP_FLAG_OVERRIDE);
        if (parseFlagEnabled(propVal) != null) {
            return evaluateStatus(Build.VERSION.SDK_INT, null, propVal, FeatureFlagUtils.FeatureFlagValue.UNKNOWN);
        }

        FeatureFlagUtils.FeatureFlagValue frameworkVal = FeatureFlagUtils.FeatureFlagValue.UNKNOWN;
        try {
            frameworkVal = PhantomProcessUtils.getFeatureFlagMonitorPhantomProcsValueString(context);
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "读取 FeatureFlagUtils 失败: " + e.getMessage());
        }

        return evaluateStatus(Build.VERSION.SDK_INT, globalVal, propVal, frameworkVal);
    }

    /**
     * 按 Android {@code FeatureFlagUtils.isEnabled()} 的优先级判定监控标志是否关闭：
     * {@code Settings.Global} → {@code persist.sys.fflag.override.*} → framework 反射值 → 默认开启。
     */
    @NonNull
    static Status evaluateStatus(int sdkInt,
                                 @Nullable String globalVal,
                                 @Nullable String propVal,
                                 @NonNull FeatureFlagUtils.FeatureFlagValue frameworkVal) {
        if (sdkInt < Build.VERSION_CODES.S) {
            return Status.NOT_APPLICABLE;
        }

        Boolean fromGlobal = parseFlagEnabled(globalVal);
        if (fromGlobal != null) {
            return fromGlobal ? Status.RESTRICTED : Status.DISABLED;
        }

        Boolean fromProp = parseFlagEnabled(propVal);
        if (fromProp != null) {
            return fromProp ? Status.RESTRICTED : Status.DISABLED;
        }

        if (frameworkVal == FeatureFlagUtils.FeatureFlagValue.FALSE) {
            return Status.DISABLED;
        }
        return Status.RESTRICTED;
    }

    /**
     * 解析 feature flag 字符串值。返回 null 表示未设置；
     * "false" / "0" 等非 true 值按 Android FeatureFlagUtils 语义视为 false（已停用限制）。
     */
    @Nullable
    static Boolean parseFlagEnabled(@Nullable String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        if ("1".equals(trimmed) || "true".equalsIgnoreCase(trimmed)) return Boolean.TRUE;
        if ("0".equals(trimmed) || "false".equalsIgnoreCase(trimmed)) return Boolean.FALSE;
        return Boolean.parseBoolean(trimmed);
    }

    /**
     * 检查系统「开发者选项」是否已开启。
     * 注意：部分高版本/定制 ROM 可能对第三方应用恒返回 0，因此返回 false 时只应视为“未确认开启”，
     * 仍需保留让用户直接尝试跳转开发者选项的入口。
     */
    public static boolean isDeveloperOptionsEnabled(@NonNull Context context) {
        try {
            return Settings.Global.getInt(
                context.getContentResolver(),
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                0
            ) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 当前系统版本是否通常在开发者选项中提供「停用子进程限制」开关。 */
    public static boolean hasDeveloperOptionsSwitch() {
        return hasDeveloperOptionsSwitch(Build.VERSION.SDK_INT);
    }

    static boolean hasDeveloperOptionsSwitch(int sdkInt) {
        return sdkInt >= FIRST_API_WITH_DEV_SWITCH;
    }

    /**
     * 构造跳转到开发者选项并自动滚动高亮「停用子进程限制」的 Intent。
     * 从 Activity 发起时不加 {@link Intent#FLAG_ACTIVITY_NEW_TASK}，确保：
     * 1) Settings 会创建新的开发者选项实例并执行滚动高亮（不会被后台旧设置页吞掉参数）；
     * 2) 用户打开开关后按返回键能直接回到本应用并立刻刷新检测状态。
     */
    @NonNull
    public static Intent buildDisableChildProcessRestrictionIntent(@Nullable Context context) {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        Bundle args = new Bundle();
        args.putString(EXTRA_FRAGMENT_ARG_KEY, PREF_KEY_DISABLE_PHANTOM_PROCESS_MONITOR);
        intent.putExtra(EXTRA_SHOW_FRAGMENT_ARGUMENTS, args);
        intent.putExtra(EXTRA_FRAGMENT_ARG_KEY, PREF_KEY_DISABLE_PHANTOM_PROCESS_MONITOR);
        if (context != null && !isActivityContext(context)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        return intent;
    }

    /** 尝试直接跳转到开发者选项并滚动定位到「停用子进程限制」，失败时逐级安全回落。 */
    @NonNull
    public static JumpResult openDisableChildProcessRestriction(@NonNull Context context) {
        if (tryStartActivity(context, buildDisableChildProcessRestrictionIntent(context))) {
            return JumpResult.OPENED_DEV_OPTIONS_HIGHLIGHTED;
        }

        Intent devPlain = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        if (!isActivityContext(context)) devPlain.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (tryStartActivity(context, devPlain)) {
            return JumpResult.OPENED_DEV_OPTIONS;
        }

        Intent info = new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS);
        if (!isActivityContext(context)) info.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (tryStartActivity(context, info)) {
            return JumpResult.OPENED_DEVICE_INFO;
        }

        Intent settings = new Intent(Settings.ACTION_SETTINGS);
        if (!isActivityContext(context)) settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (tryStartActivity(context, settings)) {
            return JumpResult.OPENED_SETTINGS;
        }

        return JumpResult.FAILED;
    }

    /** 打开「关于手机」页，方便尚未开启开发者选项的用户连续点击版本号开启。 */
    public static boolean openDeviceInfoSettings(@NonNull Context context) {
        Intent info = new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS);
        if (!isActivityContext(context)) info.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (tryStartActivity(context, info)) {
            return true;
        }
        Intent settings = new Intent(Settings.ACTION_SETTINGS);
        if (!isActivityContext(context)) settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return tryStartActivity(context, settings);
    }

    private static boolean isActivityContext(@Nullable Context context) {
        Context cur = context;
        while (cur instanceof ContextWrapper) {
            if (cur instanceof Activity) return true;
            Context next = ((ContextWrapper) cur).getBaseContext();
            if (next == null || next == cur) return false;
            cur = next;
        }
        return false;
    }

    private static boolean tryStartActivity(@NonNull Context context, @NonNull Intent intent) {
        try {
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "跳转设置失败 (" + intent.getAction() + "): " + e.getMessage());
            return false;
        }
    }

    public static boolean isLaunchPromptDismissed(@NonNull Context context) {
        return prefs(context).getBoolean(KEY_PROMPT_DISMISSED, false);
    }

    public static void setLaunchPromptDismissed(@NonNull Context context, boolean dismissed) {
        prefs(context).edit().putBoolean(KEY_PROMPT_DISMISSED, dismissed).apply();
    }

    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 通过反射读取系统属性（不 fork 子进程，可在主线程安全调用）。 */
    @Nullable
    private static String readSystemProperty(@NonNull String key) {
        try {
            @SuppressLint("PrivateApi")
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object val = get.invoke(null, key, "");
            return val instanceof String ? (String) val : null;
        } catch (Exception e) {
            return null;
        }
    }
}
