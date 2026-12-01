package io.github.rczlin.sidekey.island;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.view.KeyEvent;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Looper;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.List;

/**
 * 没有可控播放器时拉起音乐（media.sh 调用，root，app_process）：
 *   MediaLaunch --recent          与控制中心空卡片的播放键相同：解冻并继续最近的历史播放器
 *   MediaLaunch <包名> [等待毫秒] 拉起指定应用：在历史里就按控制中心方式继续；否则对它的会话 play()；
 *                                 再不行把“播放”媒体键显式发给它的接收器，后台起播。全程不打开界面。
 *   MediaLaunch --resume          有暂停的会话时：对控制中心卡片显示的那个会话 play()
 *   MediaLaunch --list            列出系统记录的历史播放器（诊断用）
 * 发出“播放”后确认会话真的进入播放状态，只对同一个应用补救；已发出但没确认到时输出 pending，
 * media.sh 不会再把“播放”交给系统（那会落到别的应用上）。只有什么都没发出去（none/error）才返回 1。
 * 输出：media.launch=history|session|button|pending|none|error，media.app=…，media.via=event|token|button，media.error=…
 */
public final class MediaLaunch {
    private MediaLaunch() {}

    public static void main(String[] argv) {
        int status;
        try {
            MediaLaunchArgs a = MediaLaunchArgs.parse(argv);
            if (Looper.myLooper() == null) Looper.prepareMainLooper();
            Context ctx = Poster.systemContext();
            MediaSessionManager msm = null;
            try {
                msm = ctx.getSystemService(MediaSessionManager.class);
            } catch (Throwable t) {
                // 拿不到会话服务：仍可走控制中心的事件方式，只是无法确认播放状态
                out("media.warn", "no MediaSessionManager: " + t);
            }
            int userId = android.os.Process.myUid() / 100000;
            switch (a.mode) {
                case LIST:
                    for (OplusMedia.Player p : OplusMedia.history()) out("player", p.pkg + "\t" + p.playerId);
                    status = 0;
                    break;
                case RECENT:
                    status = recent(ctx, msm, userId) ? 0 : 1;
                    break;
                case RESUME:
                    status = resumeSession(ctx, msm, userId) ? 0 : 1;
                    break;
                default:
                    status = app(ctx, msm, userId, a) ? 0 : 1;
            }
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null) root = root.getCause();
            out("media.launch", "error");
            out("media.error", root.getClass().getSimpleName() + ": " + root.getMessage());
            status = 1;
        }
        System.out.flush();
        System.exit(status);
    }

    /**
     * 有会话但都没在播放（暂停）时：与控制中心卡片一样，对它显示的那个会话 play()。
     * 选哪个：历史播放器顺序里最靠前、且有活动会话的应用；否则系统会话栈第一个（最近活动的）。
     * 没有可控的活动会话时输出 media.launch=none（media.sh 再按“没有播放时”的设置处理）。
     */
    private static boolean resumeSession(Context ctx, MediaSessionManager msm, int userId) {
        if (msm == null) {
            out("media.launch", "none");
            out("media.error", "no MediaSessionManager");
            return false;
        }
        List<MediaController> active = new ArrayList<>();
        for (MediaController c : msm.getActiveSessions(null)) {
            PlaybackState st = c.getPlaybackState();
            if (st == null) continue;
            int v = st.getState();
            if (v == PlaybackState.STATE_NONE || v == PlaybackState.STATE_STOPPED || v == PlaybackState.STATE_ERROR) continue;
            if (isPlaying(c)) {
                out("media.app", c.getPackageName());
                out("media.launch", "session");
                return true;
            }
            active.add(c);
        }
        if (active.isEmpty()) {
            out("media.launch", "none");
            out("media.error", "no active session");
            return false;
        }
        MediaController pick = active.get(0);
        try {
            outer:
            for (OplusMedia.Player p : OplusMedia.available() ? OplusMedia.history() : new ArrayList<OplusMedia.Player>()) {
                for (MediaController c : active) {
                    if (p.pkg.equals(c.getPackageName())) {
                        pick = c;
                        break outer;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 历史接口不可用：用会话栈顺序
        }
        String pkg = pick.getPackageName();
        out("media.app", pkg);
        OplusMedia.unfreeze(ctx, pkg, userId);
        pick.getTransportControls().play();
        out("media.via", "session");
        out("media.launch", waitPlaying(msm, pkg, CONFIRM_MS) ? "session" : "pending");
        return true;
    }

    private static boolean recent(Context ctx, MediaSessionManager msm, int userId) throws Exception {
        if (!OplusMedia.available()) {
            out("media.launch", "none");
            out("media.error", "not ColorOS media center");
            return false;
        }
        List<OplusMedia.Player> history = OplusMedia.history();
        if (history.isEmpty()) {
            out("media.launch", "none");
            out("media.error", "no history player");
            return false;
        }
        return resumeHistory(ctx, msm, userId, history.get(0));
    }

    /**
     * 控制中心空卡片的播放键：对历史第一项解冻并发“播放”事件，界面转圈最多等 20 秒。
     * 冻结过的应用冷启动常要好几秒，所以这里耐心等，期间只对同一个应用补救
     * （会话出现但没播 → play()；一直没有会话 → 把播放键发给它自己的接收器），
     * 绝不再把“播放”交给系统的其他应用，避免恢复错应用。
     */
    private static boolean resumeHistory(Context ctx, MediaSessionManager msm, int userId, OplusMedia.Player p) throws Exception {
        OplusMedia.unfreeze(ctx, p.pkg, userId);
        out("media.app", p.pkg);
        boolean sent;
        try {
            out("media.via", OplusMedia.resume(ctx, p));
            sent = true;
        } catch (Throwable t) {
            out("media.warn", "history event: " + t);
            sent = false;
        }
        if (!sent) {
            if (!sendButton(ctx, p.pkg)) return noReceiver(p.pkg);
            out("media.via", "button");
        }
        return settle(ctx, msm, p.pkg, CONFIRM_HISTORY_MS, sent, "history");
    }

    private static final long CONFIRM_MS = 3000;
    private static final long CONFIRM_HISTORY_MS = 10000;
    private static final long NUDGE_MS = 3000;
    private static final long BUTTON_AFTER_MS = 4000;

    /** 指定应用：全程不打开应用界面，与控制中心一致只在后台让它播放。 */
    private static boolean app(Context ctx, MediaSessionManager msm, int userId, MediaLaunchArgs a) throws Exception {
        out("media.app", a.pkg);
        if (OplusMedia.available()) {
            try {
                for (OplusMedia.Player p : OplusMedia.history()) {
                    if (a.pkg.equals(p.pkg)) return resumeHistory(ctx, msm, userId, p);
                }
            } catch (Throwable ignored) {
                // 历史接口不可用：继续下面的方式
            }
        }
        OplusMedia.unfreeze(ctx, a.pkg, userId);
        long wait = Math.max(a.waitMs, CONFIRM_HISTORY_MS);
        if (play(msm, a.pkg)) {
            out("media.via", "session");
            return settle(ctx, msm, a.pkg, wait, true, "session");
        }
        if (!sendButton(ctx, a.pkg)) return noReceiver(a.pkg);
        out("media.via", "button");
        return settle(ctx, msm, a.pkg, wait, false, "button");
    }

    /**
     * 发出“播放”后等它真的播起来，只对同一个应用补救。
     * 播起来 → media.launch=<how>；等不到 → media.launch=pending（已发出，不再交给别的应用）。
     */
    private static boolean settle(Context ctx, MediaSessionManager msm, String pkg, long waitMs, boolean mayButton, String how) {
        if (msm == null) {
            SystemClock.sleep(1000);
            out("media.confirm", "skip");
            out("media.launch", how);
            return true;
        }
        long t0 = SystemClock.elapsedRealtime();
        boolean nudged = false;
        boolean buttoned = !mayButton;
        while (SystemClock.elapsedRealtime() - t0 < waitMs) {
            MediaController c = find(msm, pkg);
            if (isPlaying(c)) {
                out("media.launch", how);
                return true;
            }
            long dt = SystemClock.elapsedRealtime() - t0;
            if (c != null && !nudged && dt >= NUDGE_MS) {
                c.getTransportControls().play();
                nudged = true;
                out("media.nudge", "play");
            }
            if (c == null && !buttoned && dt >= BUTTON_AFTER_MS) {
                buttoned = true;
                if (sendButton(ctx, pkg)) out("media.nudge", "button");
            }
            SystemClock.sleep(200);
        }
        out("media.launch", "pending");
        return true;
    }

    private static boolean noReceiver(String pkg) {
        out("media.launch", "none");
        out("media.error", pkg + " has no media button receiver");
        return false;
    }

    /**
     * 把 KEYCODE_MEDIA_PLAY 显式发给应用声明的媒体按键接收器（androidx MediaButtonReceiver 等），
     * 它会在后台启动自己的播放服务并开始播放，和耳机按键唤起一样，不会打开界面。
     */
    private static boolean sendButton(Context ctx, String pkg) {
        Intent q = new Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg);
        List<ResolveInfo> receivers = ctx.getPackageManager().queryBroadcastReceivers(q, PackageManager.MATCH_ALL);
        if (receivers.isEmpty()) return false;
        long now = SystemClock.uptimeMillis();
        for (ResolveInfo r : receivers) {
            for (int action : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
                Intent i = new Intent(Intent.ACTION_MEDIA_BUTTON)
                        .setComponent(new ComponentName(r.activityInfo.packageName, r.activityInfo.name))
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                        .putExtra(Intent.EXTRA_KEY_EVENT, new KeyEvent(now, now, action, KeyEvent.KEYCODE_MEDIA_PLAY, 0));
                ctx.sendBroadcast(i);
            }
        }
        return true;
    }

    private static MediaController find(MediaSessionManager msm, String pkg) {
        if (msm == null) return null;
        for (MediaController c : msm.getActiveSessions(null)) {
            if (pkg.equals(c.getPackageName())) return c;
        }
        return null;
    }

    private static boolean play(MediaSessionManager msm, String pkg) {
        MediaController c = find(msm, pkg);
        if (c == null) return false;
        c.getTransportControls().play();
        return true;
    }

    private static boolean isPlaying(MediaController c) {
        PlaybackState s = c == null ? null : c.getPlaybackState();
        if (s == null) return false;
        int st = s.getState();
        return st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
                || st == PlaybackState.STATE_CONNECTING || st == PlaybackState.STATE_FAST_FORWARDING
                || st == PlaybackState.STATE_REWINDING;
    }

    private static boolean waitPlaying(MediaSessionManager msm, String pkg, long ms) {
        if (msm == null) {
            // 无法确认：事件已发出，按成功处理，避免再补一次播放键
            SystemClock.sleep(Math.min(ms, 1000));
            out("media.confirm", "skip");
            return true;
        }
        long deadline = SystemClock.elapsedRealtime() + ms;
        do {
            if (isPlaying(find(msm, pkg))) return true;
            SystemClock.sleep(150);
        } while (SystemClock.elapsedRealtime() < deadline);
        return false;
    }

    private static void out(String k, String v) {
        System.out.println(k + "=" + (v == null ? "" : v.replace('\n', ' ')));
    }
}
