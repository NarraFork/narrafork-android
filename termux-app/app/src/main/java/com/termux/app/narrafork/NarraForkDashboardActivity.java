package com.termux.app.narrafork;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.app.NarraForkBootstrapBridge;
import com.termux.app.TermuxActivity;

/**
 * NarraFork 主界面（自定义菜单）。
 *
 * 状态区 + 端口配置 + [启动/停止] + [打开 NarraFork(WebView)] + [打开终端]。
 * 不嵌入终端视图；终端仅作为逃生通道跳转到 TermuxActivity。
 */
public final class NarraForkDashboardActivity extends AppCompatActivity {

    private TextView statusDot;
    private TextView statusText;
    private View phantomCard;
    private TextView phantomDesc;
    private Button btnPhantomJump;
    private EditText portInput;
    private Button btnToggle;
    private Button btnOpen;
    private Button btnTerminal;
    private Button btnBackup;
    private ScrollView logScroll;
    private TextView logView;

    @Nullable
    private NarraForkPhantomProcess.Status lastPhantomStatus;
    @Nullable
    private Boolean lastDevOptionsEnabled;
    private boolean phantomPromptShown = false;
    private boolean pendingAutoOpenAfterPrompt = false;
    @Nullable
    private AlertDialog phantomPromptDialog;

    /**
     * 本次进入应用是否已经自动跳过 WebView。
     *
     * 用来避免「从 WebView 按返回回到菜单 → 又被立刻弹回 WebView」这种关不掉的循环：
     * 自动跳转只在一次 Activity 生命周期内做一次，之后由用户主动点按钮。
     */
    private boolean autoOpenDone = false;

    /**
     * 用户是否已主动跳到别的界面（备份/恢复、终端、系统设置…）。
     *
     * 自动启动要等服务就绪（可能几十秒），这期间用户完全可能自己点进「备份/恢复」或去系统设置关限制。
     * 如果那时仍然无条件跳 WebView，就会把用户正在操作的界面抢掉。
     */
    private boolean userNavigatedAway = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable healthPoller = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            handler.postDelayed(this, 3000);
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_narrafork_dashboard);

        statusDot = findViewById(R.id.nf_status_dot);
        statusText = findViewById(R.id.nf_status_text);
        phantomCard = findViewById(R.id.nf_phantom_card);
        phantomDesc = findViewById(R.id.nf_phantom_desc);
        btnPhantomJump = findViewById(R.id.nf_btn_phantom_jump);
        portInput = findViewById(R.id.nf_port_input);
        btnToggle = findViewById(R.id.nf_btn_toggle);
        btnOpen = findViewById(R.id.nf_btn_open);
        btnTerminal = findViewById(R.id.nf_btn_terminal);
        btnBackup = findViewById(R.id.nf_btn_backup);
        logScroll = findViewById(R.id.nf_log_scroll);
        logView = findViewById(R.id.nf_log);

        portInput.setText(String.valueOf(NarraForkController.getPort(this)));
        portInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override
            public void afterTextChanged(Editable s) {
                try {
                    int p = Integer.parseInt(s.toString().trim());
                    if (p > 0 && p < 65536) NarraForkController.setPort(NarraForkDashboardActivity.this, p);
                } catch (NumberFormatException ignored) {}
            }
        });

        btnPhantomJump.setOnClickListener(v -> onPhantomJumpClicked());
        btnToggle.setOnClickListener(v -> onToggle());
        btnOpen.setOnClickListener(v -> openWebView());
        btnTerminal.setOnClickListener(v -> {
            userNavigatedAway = true;
            startActivity(new Intent(this, TermuxActivity.class));
        });
        btnBackup.setOnClickListener(v -> {
            userNavigatedAway = true;
            startActivity(new Intent(this, NarraForkBackupActivity.class));
        });

        // 区分两种进入方式：
        //  - 点桌面图标（LAUNCHER）：这是"我要用 NarraFork"，应当自动启动并进 WebView
        //  - 长按图标选「控制面板」：这是"我要排查/改配置"，就该停在这个面板上
        // 判据是 intent 的 category：LAUNCHER 只在前者出现。
        Intent launchIntent = getIntent();
        boolean fromLauncher = launchIntent != null
            && launchIntent.hasCategory(Intent.CATEGORY_LAUNCHER);
        if (!fromLauncher) {
            userNavigatedAway = true; // 抑制自动跳转，留在面板
            appendLog("已进入控制面板（不会自动跳转）");
        }

        refreshPhantomProcessState();
        if (fromLauncher) {
            maybeShowPhantomLaunchPrompt();
        }

        // 首启：先确保 Termux bootstrap 已解包，再做 NarraFork 自己的安装。
        //
        // 顺序不能颠倒：容器导入要用 $PREFIX/bin/bash + proot-distro，而这些文件由
        // bootstrap 解包产生。原版 Termux 只在 TermuxActivity 里触发解包，而这里
        // Dashboard 才是 LAUNCHER，所以必须自己触发一次，否则安装器会因为
        // 「可执行文件不存在」而失败（表现为 exitCode 为 null、无任何输出）。
        ensureBootstrapThenInstall();
    }

    /** 先解包 bootstrap（已解包则立即继续），再按需跑 NarraFork 安装流程。 */
    private void ensureBootstrapThenInstall() {
        btnToggle.setEnabled(false);
        appendLog("检查运行环境…");
        try {
            NarraForkBootstrapBridge.setupBootstrapIfNeeded(this, () -> runOnUiThread(() -> {
                appendLog("✓ 运行环境就绪");
                btnToggle.setEnabled(true);
                if (!NarraForkInstaller.isInstalled(this)) {
                    startInstall();
                } else {
                    // 环境已就绪：直接自动启动并在就绪后跳进 WebView。
                    // 打开一个专门为 NarraFork 做的应用却还要再点一次「启动」，是多余的。
                    autoStartAndOpen();
                }
            }));
        } catch (Exception e) {
            appendLog("✗ 环境准备失败：" + e.getMessage());
            btnToggle.setEnabled(true);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPhantomProcessState();
        handler.post(healthPoller);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(healthPoller);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
        dismissPhantomDialog();
    }

    // ── Android 子进程数量限制检测与跳转 ────────────────────────────────────

    private void refreshPhantomProcessState() {
        NarraForkPhantomProcess.Status status = NarraForkPhantomProcess.getStatus(this);
        boolean devEnabled = NarraForkPhantomProcess.isDeveloperOptionsEnabled(this);
        boolean hasSwitch = NarraForkPhantomProcess.hasDeveloperOptionsSwitch();

        if (status == NarraForkPhantomProcess.Status.RESTRICTED) {
            phantomCard.setVisibility(View.VISIBLE);
            if (hasSwitch && devEnabled) {
                phantomDesc.setText("系统可能会终止后台子进程（Signal 9）。检测到已开启开发者选项，点击可直接跳转并定位到「停用子进程限制」，打开开关后返回即可。");
                btnPhantomJump.setText("前往关闭子进程限制");
            } else if (hasSwitch) {
                phantomDesc.setText("系统可能会终止后台子进程（Signal 9）。请先开启开发者选项，再跳转打开「停用子进程限制」；若已开启也可直接尝试跳转。");
                btnPhantomJump.setText("去关闭子进程限制");
            } else {
                phantomDesc.setText("Android 12 默认限制子进程数量（Signal 9），部分机型开发者选项无此开关，可能需要通过 ADB 解除。");
                btnPhantomJump.setText("跳转设置 / 查看 ADB 命令");
            }
            if (Boolean.FALSE.equals(lastDevOptionsEnabled) && devEnabled && hasSwitch) {
                appendLog("✓ 已检测到开发者选项已开启，点击上方按钮可直达「停用子进程限制」");
            }
        } else {
            phantomCard.setVisibility(View.GONE);
            dismissPhantomDialog();
            if (lastPhantomStatus == NarraForkPhantomProcess.Status.RESTRICTED
                && status == NarraForkPhantomProcess.Status.DISABLED) {
                appendLog("✓ 已检测到 Android 子进程数量限制已关闭");
            }
        }

        lastPhantomStatus = status;
        lastDevOptionsEnabled = devEnabled;
    }

    private void onPhantomJumpClicked() {
        userNavigatedAway = true;
        pendingAutoOpenAfterPrompt = false;

        boolean devEnabled = NarraForkPhantomProcess.isDeveloperOptionsEnabled(this);
        boolean hasSwitch = NarraForkPhantomProcess.hasDeveloperOptionsSwitch();
        if (hasSwitch && devEnabled) {
            jumpToDisableChildProcessRestriction();
        } else if (hasSwitch) {
            showDevOptionsGuideDialog(false);
        } else {
            showAndroid12PhantomDialog(false);
        }
    }

    private void maybeShowPhantomLaunchPrompt() {
        if (phantomPromptShown) return;
        if (lastPhantomStatus != NarraForkPhantomProcess.Status.RESTRICTED) return;
        if (NarraForkPhantomProcess.isLaunchPromptDismissed(this)) return;
        phantomPromptShown = true;

        boolean devEnabled = NarraForkPhantomProcess.isDeveloperOptionsEnabled(this);
        boolean hasSwitch = NarraForkPhantomProcess.hasDeveloperOptionsSwitch();
        if (hasSwitch && devEnabled) {
            dismissPhantomDialog();
            phantomPromptDialog = new AlertDialog.Builder(this)
                .setTitle("建议关闭 Android 子进程限制")
                .setMessage("当前设备开启了 Android 子进程数量限制，NarraFork 运行时可能被系统直接终止（Signal 9）。\n\n"
                    + "检测到已开启「开发者选项」，点击「前往关闭」将直接跳转并滚动定位到「停用子进程限制」，打开开关后按返回即可。")
                .setPositiveButton("前往关闭", (d, w) -> {
                    userNavigatedAway = true;
                    pendingAutoOpenAfterPrompt = false;
                    jumpToDisableChildProcessRestriction();
                })
                .setNegativeButton("暂不提示", (d, w) -> {
                    NarraForkPhantomProcess.setLaunchPromptDismissed(this, true);
                    resumeAutoOpenIfPending();
                })
                .setOnCancelListener(d -> resumeAutoOpenIfPending())
                .show();
        } else if (hasSwitch) {
            showDevOptionsGuideDialog(true);
        } else {
            showAndroid12PhantomDialog(true);
        }
    }

    private void showDevOptionsGuideDialog(boolean isLaunchPrompt) {
        dismissPhantomDialog();
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
            .setTitle(isLaunchPrompt ? "建议关闭 Android 子进程限制" : "关闭 Android 子进程限制")
            .setMessage("当前设备开启了 Android 子进程数量限制，NarraFork 运行时可能被系统终止（Signal 9）。\n\n"
                + "未检测到「开发者选项」处于开启状态：\n"
                + "1. 点「先开启开发者选项」进入「关于手机」，连续点击「版本号」7 次；\n"
                + "2. 返回本页面后即可一键跳转并定位到「停用子进程限制」。\n\n"
                + "若您已开启开发者选项（部分定制系统不对外暴露开启状态），可直接点「直接跳转开发者选项」。")
            .setPositiveButton("直接跳转开发者选项", (d, w) -> {
                userNavigatedAway = true;
                pendingAutoOpenAfterPrompt = false;
                jumpToDisableChildProcessRestriction();
            })
            .setNeutralButton("先开启开发者选项", (d, w) -> {
                userNavigatedAway = true;
                pendingAutoOpenAfterPrompt = false;
                openDeviceInfoForDevOptions();
            });

        if (isLaunchPrompt) {
            builder.setNegativeButton("暂不提示", (d, w) -> {
                NarraForkPhantomProcess.setLaunchPromptDismissed(this, true);
                resumeAutoOpenIfPending();
            });
            builder.setOnCancelListener(d -> resumeAutoOpenIfPending());
        } else {
            builder.setNegativeButton("取消", null);
        }
        phantomPromptDialog = builder.show();
    }

    private void showAndroid12PhantomDialog(boolean isLaunchPrompt) {
        dismissPhantomDialog();
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
            .setTitle(isLaunchPrompt ? "建议关闭 Android 子进程限制" : "Android 12 子进程数量限制")
            .setMessage("Android 12 默认限制后台子进程数量，超出时 NarraFork 可能被系统结束（Signal 9）。\n\n"
                + "部分 Android 12 机型在开发者选项中提供「停用子进程限制」开关；若无此开关，可连接电脑通过 ADB 执行：\n\n"
                + NarraForkPhantomProcess.ADB_COMMANDS)
            .setPositiveButton("尝试跳转开发者选项", (d, w) -> {
                userNavigatedAway = true;
                pendingAutoOpenAfterPrompt = false;
                jumpToDisableChildProcessRestriction();
            })
            .setNeutralButton("复制 ADB 命令", (d, w) -> {
                copyAdbCommands();
                if (isLaunchPrompt) resumeAutoOpenIfPending();
            });

        if (isLaunchPrompt) {
            builder.setNegativeButton("暂不提示", (d, w) -> {
                NarraForkPhantomProcess.setLaunchPromptDismissed(this, true);
                resumeAutoOpenIfPending();
            });
            builder.setOnCancelListener(d -> resumeAutoOpenIfPending());
        } else {
            builder.setNegativeButton("关闭", null);
        }
        phantomPromptDialog = builder.show();
    }

    private void jumpToDisableChildProcessRestriction() {
        NarraForkPhantomProcess.JumpResult result =
            NarraForkPhantomProcess.openDisableChildProcessRestriction(this);
        switch (result) {
            case OPENED_DEV_OPTIONS_HIGHLIGHTED:
                appendLog("→ 已跳转开发者选项并定位「停用子进程限制」（部分机型名为「禁用子进程限制」），打开开关后返回即可");
                break;
            case OPENED_DEV_OPTIONS:
                appendLog("→ 已打开开发者选项，请手动向下找到并打开「停用子进程限制」后返回");
                break;
            case OPENED_DEVICE_INFO:
                appendLog("→ 无法直达开发者选项，已打开「关于手机」：请连续点击版本号 7 次开启开发者选项后再回来");
                break;
            case OPENED_SETTINGS:
                appendLog("→ 已打开系统设置，请进入「开发者选项」并打开「停用子进程限制」");
                break;
            case FAILED:
                appendLog("✗ 无法自动打开系统设置，请手动前往：设置 → 开发者选项 → 停用子进程限制");
                break;
        }
    }

    private void openDeviceInfoForDevOptions() {
        boolean opened = NarraForkPhantomProcess.openDeviceInfoSettings(this);
        if (opened) {
            appendLog("→ 已打开「关于手机」：请连续点击「版本号」7 次开启开发者选项，然后按返回键回到此处即可一键跳转");
        } else {
            appendLog("✗ 无法自动打开「关于手机」，请手动在系统设置中开启开发者选项");
        }
    }

    private void copyAdbCommands() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("NarraFork ADB", NarraForkPhantomProcess.ADB_COMMANDS));
            Toast.makeText(this, "已复制 ADB 命令", Toast.LENGTH_SHORT).show();
            appendLog("✓ 已复制解除子进程限制的 ADB 命令到剪贴板");
        }
    }

    private boolean isPhantomDialogShowing() {
        return phantomPromptDialog != null && phantomPromptDialog.isShowing();
    }

    private void dismissPhantomDialog() {
        if (phantomPromptDialog != null) {
            if (phantomPromptDialog.isShowing()) {
                phantomPromptDialog.dismiss();
            }
            phantomPromptDialog = null;
        }
    }

    private void resumeAutoOpenIfPending() {
        if (pendingAutoOpenAfterPrompt && !userNavigatedAway && !isFinishing()) {
            pendingAutoOpenAfterPrompt = false;
            appendLog("正在打开界面…");
            openWebView();
        }
    }

    /**
     * 自动启动 NarraFork，就绪后自动跳进 WebView。
     *
     * 设计取舍：
     *  - 只在「本次进入应用还没自动跳过」时跳一次（autoOpenDone），否则用户从 WebView
     *    按返回键回到菜单会被立刻又弹进去，等于关不掉。
     *  - 已在运行就直接跳，不重复启动。
     *  - 启动失败/超时不强跳，把状态留在菜单上让用户能看到日志。
     */
    private void autoStartAndOpen() {
        if (autoOpenDone) return;
        autoOpenDone = true;
        // 注意：这里不能重置 userNavigatedAway。
        // 从长按快捷方式进入控制面板时，onCreate 已把它置为 true 以抑制自动跳转；
        // 在这里清零会把那个意图擦掉，用户又被弹进 WebView。
        // 服务仍然照常自动启动，只是不跳转。

        new Thread(() -> {
            int port = NarraForkController.getPort(this);
            boolean already = NarraForkController.isRunning(port, 1000);
            if (!already) {
                runOnUiThread(() -> appendLog("自动启动 NarraFork（端口 " + port + "）…"));
                NarraForkController.start(this);
            } else {
                runOnUiThread(() -> appendLog("NarraFork 已在运行"));
            }

            // 等待就绪。首启要生成 CA + 证书 + 建库，给足时间；每 2s 探一次。
            int waitedMs = 0;
            final int stepMs = 2000;
            final int maxMs = 180_000;
            boolean up = already;
            while (!up && waitedMs < maxMs) {
                try {
                    Thread.sleep(stepMs);
                } catch (InterruptedException e) {
                    return;
                }
                waitedMs += stepMs;
                up = NarraForkController.isRunning(port, 1500);
            }

            final boolean ready = up;
            final int secs = waitedMs / 1000;
            runOnUiThread(() -> {
                refreshStatus();
                if (ready) {
                    // 等待期间用户可能已经自己点进了别的界面（例如「备份/恢复」、终端或系统设置）。
                    // 这时把他弹进 WebView 是在抢焦点、打断操作，所以只记录不跳转。
                    if (userNavigatedAway) {
                        appendLog("✓ 已就绪（" + secs + "s）");
                        return;
                    }
                    if (isPhantomDialogShowing()) {
                        pendingAutoOpenAfterPrompt = true;
                        appendLog("✓ 已就绪（" + secs + "s），等待确认子进程限制提示…");
                        return;
                    }
                    appendLog("✓ 已就绪（" + secs + "s），正在打开界面…");
                    openWebView();
                } else {
                    appendLog("✗ 等待超时（" + secs + "s），未自动打开。");
                    appendLog("可点「启动」重试，或进「终端」查看原因。");
                }
            });
        }, "nf-autostart").start();
    }

    /**
     * 启动 / 停止切换。
     *
     * isRunning() 必须在后台线程调用：它是同步 HTTP 请求，在 UI 线程会抛
     * NetworkOnMainThreadException，而 probe() 里的 catch 会把它当成"服务没在跑"
     * 一并吞掉 —— 于是按钮永远走启动分支，表现为「点停止却又启动了一次」。
     * 这正是之前的真实 bug，所以这里不能图省事同步判定。
     */
    private void onToggle() {
        btnToggle.setEnabled(false);
        int port = NarraForkController.getPort(this);
        new Thread(() -> {
            boolean running = NarraForkController.isRunning(port, 1200);
            runOnUiThread(() -> {
                btnToggle.setEnabled(true);
                if (running) {
                    appendLog("停止 NarraFork…");
                    NarraForkController.stop(this);
                    // 停止需要一点时间（要杀 proot 里的进程），多刷几次状态。
                    handler.postDelayed(this::refreshStatus, 2000);
                    handler.postDelayed(this::refreshStatus, 5000);
                } else {
                    appendLog("启动 NarraFork（端口 " + port + "）…");
                    NarraForkController.start(this);
                    handler.postDelayed(this::refreshStatus, 3000);
                }
            });
        }, "nf-toggle").start();
    }

    private void openWebView() {
        Intent i = new Intent(this, NarraForkWebViewActivity.class);
        i.putExtra(NarraForkWebViewActivity.EXTRA_URL, NarraForkController.getUrl(this));
        startActivity(i);
    }

    private void refreshStatus() {
        int port = NarraForkController.getPort(this);
        new Thread(() -> {
            boolean running = NarraForkController.isRunning(port, 800);
            runOnUiThread(() -> {
                statusDot.setText(running ? "●" : "○");
                statusDot.setTextColor(running ? 0xFF3FB950 : 0xFF8B949E);
                statusText.setText(running
                    ? "运行中 · " + NarraForkController.getUrl(this)
                    : (NarraForkInstaller.isInstalled(this) ? "已停止" : "未安装（正在准备…）"));
                btnToggle.setText(running ? "停止" : "启动");
                btnOpen.setEnabled(running);
            });
        }, "nf-health").start();
    }

    private void startInstall() {
        btnToggle.setEnabled(false);
        appendLog("首次运行，正在安装 NarraFork 环境…");
        NarraForkInstaller.install(this, new NarraForkInstaller.Callback() {
            @Override
            public void onLog(String line) {
                runOnUiThread(() -> appendLog(line));
            }

            @Override
            public void onDone(boolean success, String error) {
                runOnUiThread(() -> {
                    btnToggle.setEnabled(true);
                    if (success) {
                        appendLog("✓ 安装完成");
                        // 首启装完直接自动起，不让用户再点一次。
                        autoStartAndOpen();
                    } else {
                        appendLog("✗ 安装失败：" + error);
                    }
                    refreshStatus();
                });
            }
        });
    }

    private void appendLog(String line) {
        logView.append(line + "\n");
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }
}
