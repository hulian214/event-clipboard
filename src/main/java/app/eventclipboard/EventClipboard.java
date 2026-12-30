package app.eventclipboard;

import java.awt.Point;
import java.awt.Toolkit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/**
 * 事件剪贴板：把一段鼠标/键盘操作当作内容来"复制"和"粘贴"。
 *
 * <pre>
 *   F8   开始录制 / 再次按下停止录制（相当于 Ctrl+C）
 *   F9   按原始绝对坐标回放（相当于 Ctrl+V；Wayland 下为相对回放）
 *   F10  按相对坐标回放：以当前鼠标位置为基准点粘贴
 *   F8   回放过程中按下 = 中断回放
 *   F12  退出程序
 * </pre>
 *
 * 本类只管状态机、事件存储和回放调度；捕获与合成由 {@link InputBackend} 实现：
 * Windows/macOS/X11 用 JNativeHook + Robot，Linux Wayland 用 evdev + uinput
 * （见 {@link LinuxEvdevBackend} 的说明）。后端自动选择，也可用
 * {@code --backend=evdev|jnativehook} 强制指定。
 */
public class EventClipboard implements InputBackend.Listener {

    // ---------- 可调参数 ----------
    /** 回放速度倍率，1.0 = 原速，2.0 = 两倍速。 */
    private static final double REPLAY_SPEED = 1.0;
    /** 回放时单个空闲间隔的上限（毫秒），避免录制时的思考停顿被原样等完。设为 Long.MAX_VALUE 表示不截断。 */
    private static final long MAX_GAP_MS = 2_000;
    /** 鼠标移动事件的最小采样间隔（毫秒），约 125Hz，防止移动事件刷爆列表。 */
    private static final long MOVE_SAMPLE_MS = 8;
    /** 按下回放键后延迟多久开始回放，给松开快捷键、切换焦点留时间。 */
    private static final long REPLAY_DELAY_MS = 400;

    // ---------- 事件模型 ----------
    private enum Type { KEY_PRESS, KEY_RELEASE, MOUSE_MOVE, MOUSE_PRESS, MOUSE_RELEASE, MOUSE_WHEEL }

    /**
     * 一条被录制的事件。
     *
     * @param offsetNanos 距录制开始的时间偏移
     * @param code        键盘事件为后端私有键码；鼠标按键事件为归一化按钮编号
     *                    （1=左键，2=右键，3=中键）；其余为 0
     * @param x           鼠标事件坐标 X（绝对像素，或 Wayland 下相对录制起点的偏移）
     * @param y           鼠标事件坐标 Y
     * @param wheel       滚轮事件的滚动量（正=向下，负=向上）
     */
    private record Rec(long offsetNanos, Type type, int code, int x, int y, int wheel) {
        static Rec key(long t, Type type, int code)       { return new Rec(t, type, code, 0, 0, 0); }
        static Rec move(long t, int x, int y)             { return new Rec(t, Type.MOUSE_MOVE, 0, x, y, 0); }
        static Rec button(long t, Type type, int b, int x, int y) { return new Rec(t, type, b, x, y, 0); }
        static Rec wheel(long t, int x, int y, int rot)   { return new Rec(t, Type.MOUSE_WHEEL, 0, x, y, rot); }
    }

    private enum State { IDLE, RECORDING, REPLAYING }

    private final InputBackend backend;
    private final Object lock = new Object();

    private volatile State state = State.IDLE;
    private volatile boolean stopReplay = false;
    private Thread replayThread;

    /** 正在录制的事件（仅录制期间使用）。 */
    private final List<Rec> recording = new ArrayList<>();
    /** 已"复制"完成、等待"粘贴"的事件序列。 */
    private volatile List<Rec> clipboard = List.of();
    private long recordStartNanos;
    /** 按下 F8 开始录制那一刻的鼠标位置，相对回放（F10）的基准点。 */
    private volatile Point recordOrigin = new Point(0, 0);
    private long lastMoveRecordedNanos;

    /** 已按下未松开的快捷键，用于忽略长按产生的重复 press 事件（否则 F8 会反复开关）。 */
    private final Set<Integer> hotkeysDown = new HashSet<>();

    public EventClipboard(InputBackend backend) {
        this.backend = backend;
    }

    public static void main(String[] args) throws Exception {
        InputBackend backend = selectBackend(args);
        EventClipboard app = new EventClipboard(backend);
        try {
            backend.start(app);
        } catch (Exception e) {
            System.err.println("启动失败：" + e.getMessage());
            if (backend instanceof JNativeHookBackend) {
                System.err.println("macOS 需要在「系统设置 > 隐私与安全性 > 辅助功能」中授权；"
                        + "Linux Wayland 请改用 evdev 后端（默认会自动选择）。");
            }
            return;
        }

        System.out.println("事件剪贴板已启动，后端：" + backend.name());
        System.out.println("""
                  F8   开始录制 / 再次按下停止（复制）
                  F9   回放（粘贴）%s
                  F10  按相对坐标回放（以当前鼠标位置为基准粘贴）
                  F8   回放中按下 = 中断回放
                  F12  退出
                """.formatted(backend.relativeOnly() ? "（Wayland 下与 F10 相同，均为相对坐标）" : "（绝对坐标）"));
        new CountDownLatch(1).await(); // 常驻后台，直到 F12 退出
    }

    private static InputBackend selectBackend(String[] args) throws Exception {
        String requested = "auto";
        for (String arg : args) {
            if (arg.startsWith("--backend=")) requested = arg.substring("--backend=".length());
        }
        boolean linux = System.getProperty("os.name", "").toLowerCase().contains("linux");
        boolean wayland = "wayland".equals(System.getenv("XDG_SESSION_TYPE"))
                || System.getenv("WAYLAND_DISPLAY") != null;

        return switch (requested) {
            case "evdev" -> new LinuxEvdevBackend();
            case "jnativehook" -> new JNativeHookBackend();
            case "auto" -> (linux && wayland) ? new LinuxEvdevBackend() : new JNativeHookBackend();
            default -> throw new IllegalArgumentException(
                    "未知后端：" + requested + "（可选 auto / evdev / jnativehook）");
        };
    }

    // ---------- 捕获回调（后端线程调用，须快速返回） ----------
    @Override
    public void hotkeyPressed(int fKey) {
        if (hotkeysDown.add(fKey)) { // 过滤长按重复事件
            onHotkey(fKey);
        }
    }

    @Override
    public void hotkeyReleased(int fKey) {
        hotkeysDown.remove(fKey);
    }

    @Override
    public void key(int code, boolean pressed) {
        if (state == State.RECORDING) {
            add(Rec.key(now(), pressed ? Type.KEY_PRESS : Type.KEY_RELEASE, code));
        }
        // 回放期间合成的事件也会被捕获，靠 state != RECORDING 天然忽略，不会形成反馈环路
    }

    @Override
    public void mouseButton(int button, boolean pressed, int x, int y) {
        if (state == State.RECORDING) {
            add(Rec.button(now(), pressed ? Type.MOUSE_PRESS : Type.MOUSE_RELEASE, button, x, y));
        }
    }

    @Override
    public void mouseMove(int x, int y) {
        if (state != State.RECORDING) return;
        long t = now();
        if (t - lastMoveRecordedNanos < MOVE_SAMPLE_MS * 1_000_000L) return; // 采样限流
        lastMoveRecordedNanos = t;
        add(Rec.move(t, x, y));
    }

    @Override
    public void mouseWheel(int x, int y, int rotation) {
        if (state == State.RECORDING) {
            add(Rec.wheel(now(), x, y, rotation));
        }
    }

    private long now() {
        return System.nanoTime() - recordStartNanos;
    }

    private void add(Rec rec) {
        synchronized (lock) {
            recording.add(rec);
        }
    }

    // ---------- 快捷键与状态机 ----------
    private void onHotkey(int fKey) {
        switch (fKey) {
            case 8 -> {
                switch (state) {
                    case IDLE -> startRecording();
                    case RECORDING -> stopRecording();
                    case REPLAYING -> {
                        stopReplay = true;
                        if (replayThread != null) replayThread.interrupt();
                        System.out.println("已请求中断回放");
                    }
                }
            }
            case 9 -> { if (state == State.IDLE) startReplay(backend.relativeOnly()); }
            case 10 -> { if (state == State.IDLE) startReplay(true); }
            case 12 -> {
                System.out.println("退出");
                System.exit(0);
            }
            default -> { }
        }
    }

    private void startRecording() {
        synchronized (lock) {
            recording.clear();
        }
        backend.onRecordingStart();
        recordOrigin = backend.cursorPosition();
        recordStartNanos = System.nanoTime();
        lastMoveRecordedNanos = Long.MIN_VALUE / 2;
        state = State.RECORDING;
        beep(1);
        System.out.println("● 开始录制……（再按 F8 停止）");
    }

    private void stopRecording() {
        synchronized (lock) {
            clipboard = List.copyOf(recording);
        }
        state = State.IDLE;
        beep(2);
        double seconds = clipboard.isEmpty() ? 0
                : clipboard.get(clipboard.size() - 1).offsetNanos() / 1e9;
        System.out.printf("■ 录制完成：%d 个事件，时长 %.1f 秒。按 F9 / F10 回放。%n",
                clipboard.size(), seconds);
    }

    // ---------- 回放 ----------
    private void startReplay(boolean relative) {
        List<Rec> events = clipboard;
        if (events.isEmpty()) {
            System.out.println("剪贴板是空的，先按 F8 录制一段操作。");
            return;
        }
        // 相对模式：偏移量 = 当前鼠标位置 - 录制开始时的鼠标位置
        // （Wayland 后端坐标本身即相对偏移，两处都为 (0,0)，偏移量自然为 0）
        Point cur = backend.cursorPosition();
        int dx = relative ? cur.x - recordOrigin.x : 0;
        int dy = relative ? cur.y - recordOrigin.y : 0;

        state = State.REPLAYING;
        stopReplay = false;
        replayThread = new Thread(() -> replay(events, dx, dy), "replay");
        replayThread.setDaemon(true);
        replayThread.start();
        System.out.println(relative ? "▶ 相对坐标回放中……（F8 中断）" : "▶ 绝对坐标回放中……（F8 中断）");
    }

    private void replay(List<Rec> events, int dx, int dy) {
        InputBackend.ReplayDevice device = backend.replayDevice();
        // 跟踪回放中按住未放的键/按钮，中断或异常时统一释放，避免按键"粘住"
        Set<Integer> pressedKeys = new HashSet<>();
        Set<Integer> pressedButtons = new HashSet<>();
        int[] lastMouse = {0, 0}; // 中断释放按钮时停在原地，不把光标拽走
        try {
            device.beginReplay();
            Thread.sleep(REPLAY_DELAY_MS);

            long replayStart = System.nanoTime();
            long prevOriginalMs = 0;
            long adjustedMs = 0;   // 经速度倍率与空闲截断修正后的时间轴

            for (Rec r : events) {
                if (stopReplay) break;

                long originalMs = r.offsetNanos() / 1_000_000L;
                long gapMs = Math.min((long) ((originalMs - prevOriginalMs) / REPLAY_SPEED), MAX_GAP_MS);
                adjustedMs += Math.max(gapMs, 0);
                prevOriginalMs = originalMs;

                long waitMs = replayStart / 1_000_000L + adjustedMs - System.nanoTime() / 1_000_000L;
                if (waitMs > 0) Thread.sleep(waitMs);
                if (stopReplay) break;

                switch (r.type()) {
                    case KEY_PRESS -> { device.key(r.code(), true); pressedKeys.add(r.code()); }
                    case KEY_RELEASE -> { device.key(r.code(), false); pressedKeys.remove(r.code()); }
                    case MOUSE_MOVE -> { device.moveTo(r.x(), r.y(), dx, dy); lastMouse[0] = r.x(); lastMouse[1] = r.y(); }
                    case MOUSE_PRESS -> {
                        device.button(r.code(), true, r.x(), r.y(), dx, dy);
                        pressedButtons.add(r.code());
                        lastMouse[0] = r.x(); lastMouse[1] = r.y();
                    }
                    case MOUSE_RELEASE -> {
                        device.button(r.code(), false, r.x(), r.y(), dx, dy);
                        pressedButtons.remove(r.code());
                        lastMouse[0] = r.x(); lastMouse[1] = r.y();
                    }
                    case MOUSE_WHEEL -> {
                        device.wheel(r.x(), r.y(), r.wheel(), dx, dy);
                        lastMouse[0] = r.x(); lastMouse[1] = r.y();
                    }
                }
            }
            System.out.println(stopReplay ? "回放已中断" : "回放完成");
        } catch (InterruptedException e) {
            System.out.println("回放已中断");
            Thread.currentThread().interrupt();
        } finally {
            pressedButtons.forEach(b -> device.button(b, false, lastMouse[0], lastMouse[1], dx, dy));
            pressedKeys.forEach(k -> device.key(k, false));
            state = State.IDLE;
        }
    }

    private static void beep(int times) {
        // 异步发声，不阻塞捕获回调线程
        Thread t = new Thread(() -> {
            for (int i = 0; i < times; i++) {
                try {
                    Toolkit.getDefaultToolkit().beep();
                    Thread.sleep(120);
                } catch (Exception ignored) {
                    return; // 无头/Wayland 环境下蜂鸣不可用，静默跳过
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }
}
