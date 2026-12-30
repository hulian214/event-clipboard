package app.eventclipboard;

import com.github.kwhat.jnativehook.GlobalScreen;
import com.github.kwhat.jnativehook.NativeHookException;
import com.github.kwhat.jnativehook.keyboard.NativeKeyEvent;
import com.github.kwhat.jnativehook.keyboard.NativeKeyListener;
import com.github.kwhat.jnativehook.mouse.NativeMouseEvent;
import com.github.kwhat.jnativehook.mouse.NativeMouseInputListener;
import com.github.kwhat.jnativehook.mouse.NativeMouseWheelEvent;
import com.github.kwhat.jnativehook.mouse.NativeMouseWheelListener;

import java.awt.AWTException;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 事件剪贴板：把一段鼠标/键盘操作当作内容来"复制"和"粘贴"。
 *
 * <pre>
 *   F8   开始录制 / 再次按下停止录制（相当于 Ctrl+C）
 *   F9   按原始绝对坐标回放（相当于 Ctrl+V）
 *   F10  按相对坐标回放：以当前鼠标位置为基准点粘贴
 *   F8   回放过程中按下 = 中断回放
 *   F12  退出程序
 * </pre>
 *
 * 原理：JNativeHook 负责全局监听（Java 标准库只能监听自己窗口内的事件），
 * java.awt.Robot 负责回放时合成事件。录制时只存"事件 + 相对时间偏移"。
 */
public class EventClipboard implements NativeKeyListener, NativeMouseInputListener, NativeMouseWheelListener {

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
     * @param code        键盘事件为 JNativeHook 的 VC_* 键码；鼠标按键事件为 JNativeHook 的按钮编号
     *                    （1=左键，2=右键，3=中键）；其余为 0
     * @param x           鼠标事件的屏幕坐标 X
     * @param y           鼠标事件的屏幕坐标 Y
     * @param wheel       滚轮事件的滚动量（正=向下，负=向上）
     */
    private record Rec(long offsetNanos, Type type, int code, int x, int y, int wheel) {
        static Rec key(long t, Type type, int vc)        { return new Rec(t, type, vc, 0, 0, 0); }
        static Rec move(long t, int x, int y)            { return new Rec(t, Type.MOUSE_MOVE, 0, x, y, 0); }
        static Rec button(long t, Type type, int b, int x, int y) { return new Rec(t, type, b, x, y, 0); }
        static Rec wheel(long t, int x, int y, int rot)  { return new Rec(t, Type.MOUSE_WHEEL, 0, x, y, rot); }
    }

    private enum State { IDLE, RECORDING, REPLAYING }

    private final Robot robot;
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

    public EventClipboard() throws AWTException {
        robot = new Robot();
        robot.setAutoDelay(0);
        robot.setAutoWaitForIdle(false);
    }

    public static void main(String[] args) throws Exception {
        // 关掉 JNativeHook 的日志噪音
        Logger logger = Logger.getLogger(GlobalScreen.class.getPackage().getName());
        logger.setLevel(Level.WARNING);
        logger.setUseParentHandlers(false);

        EventClipboard app = new EventClipboard();
        try {
            GlobalScreen.registerNativeHook();
        } catch (NativeHookException e) {
            System.err.println("全局钩子注册失败：" + e.getMessage());
            System.err.println("macOS 需要在「系统设置 > 隐私与安全性 > 辅助功能」中授权；Linux 需要 X11（Wayland 不支持）。");
            return;
        }
        GlobalScreen.addNativeKeyListener(app);
        GlobalScreen.addNativeMouseListener(app);
        GlobalScreen.addNativeMouseMotionListener(app);
        GlobalScreen.addNativeMouseWheelListener(app);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { GlobalScreen.unregisterNativeHook(); } catch (NativeHookException ignored) { }
        }));

        System.out.println("""
                事件剪贴板已启动：
                  F8   开始录制 / 再次按下停止（复制）
                  F9   按绝对坐标回放（粘贴）
                  F10  按相对坐标回放（以当前鼠标位置为基准粘贴）
                  F8   回放中按下 = 中断回放
                  F12  退出
                """);
        new CountDownLatch(1).await(); // 常驻后台，直到 F12 退出
    }

    // ---------- 录制：键盘 ----------
    @Override
    public void nativeKeyPressed(NativeKeyEvent e) {
        int code = e.getKeyCode();
        if (isHotkey(code)) {
            if (hotkeysDown.add(code)) {   // 过滤长按重复事件
                onHotkey(code);
            }
            return;                        // 快捷键本身不录制
        }
        if (state == State.RECORDING) {
            add(Rec.key(now(), Type.KEY_PRESS, code));
        }
        // 回放期间 Robot 合成的事件也会被钩子捕获，靠 state != RECORDING 天然忽略，不会形成反馈环路
    }

    @Override
    public void nativeKeyReleased(NativeKeyEvent e) {
        int code = e.getKeyCode();
        if (isHotkey(code)) {
            hotkeysDown.remove(code);
            return;
        }
        if (state == State.RECORDING) {
            add(Rec.key(now(), Type.KEY_RELEASE, code));
        }
    }

    // nativeKeyTyped 不录制：press/release 已足够，typed 会导致重复输入

    // ---------- 录制：鼠标 ----------
    @Override
    public void nativeMousePressed(NativeMouseEvent e) {
        if (state == State.RECORDING) {
            add(Rec.button(now(), Type.MOUSE_PRESS, e.getButton(), e.getX(), e.getY()));
        }
    }

    @Override
    public void nativeMouseReleased(NativeMouseEvent e) {
        if (state == State.RECORDING) {
            add(Rec.button(now(), Type.MOUSE_RELEASE, e.getButton(), e.getX(), e.getY()));
        }
    }

    // nativeMouseClicked 不录制：press + release 已完整表达一次点击

    @Override
    public void nativeMouseMoved(NativeMouseEvent e)   { recordMove(e); }

    @Override
    public void nativeMouseDragged(NativeMouseEvent e) { recordMove(e); }

    private void recordMove(NativeMouseEvent e) {
        if (state != State.RECORDING) return;
        long t = now();
        if (t - lastMoveRecordedNanos < MOVE_SAMPLE_MS * 1_000_000L) return; // 采样限流
        lastMoveRecordedNanos = t;
        add(Rec.move(t, e.getX(), e.getY()));
    }

    @Override
    public void nativeMouseWheelMoved(NativeMouseWheelEvent e) {
        if (state != State.RECORDING) return;
        // Robot 只支持垂直滚轮，水平滚轮事件跳过
        if (e.getWheelDirection() == NativeMouseWheelEvent.WHEEL_HORIZONTAL_DIRECTION) return;
        add(Rec.wheel(now(), e.getX(), e.getY(), e.getWheelRotation()));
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
    private boolean isHotkey(int code) {
        return code == NativeKeyEvent.VC_F8
                || code == NativeKeyEvent.VC_F9
                || code == NativeKeyEvent.VC_F10
                || code == NativeKeyEvent.VC_F12;
    }

    private void onHotkey(int code) {
        switch (code) {
            case NativeKeyEvent.VC_F8 -> {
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
            case NativeKeyEvent.VC_F9 -> { if (state == State.IDLE) startReplay(false); }
            case NativeKeyEvent.VC_F10 -> { if (state == State.IDLE) startReplay(true); }
            case NativeKeyEvent.VC_F12 -> {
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
        recordOrigin = currentMouse();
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
        Point cur = currentMouse();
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
        // 跟踪回放中按住未放的键/按钮，中断或异常时统一释放，避免按键"粘住"
        Set<Integer> pressedKeys = new HashSet<>();
        Set<Integer> pressedButtons = new HashSet<>();
        try {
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
                    case KEY_PRESS -> {
                        Integer vk = VC_TO_VK.get(r.code());
                        if (vk != null) { robot.keyPress(vk); pressedKeys.add(vk); }
                        else System.out.println("跳过无法映射的键：VC=" + r.code());
                    }
                    case KEY_RELEASE -> {
                        Integer vk = VC_TO_VK.get(r.code());
                        if (vk != null) { robot.keyRelease(vk); pressedKeys.remove(vk); }
                    }
                    case MOUSE_MOVE -> robot.mouseMove(r.x() + dx, r.y() + dy);
                    case MOUSE_PRESS -> {
                        robot.mouseMove(r.x() + dx, r.y() + dy);
                        int mask = awtButtonMask(r.code());
                        if (mask != 0) { robot.mousePress(mask); pressedButtons.add(mask); }
                    }
                    case MOUSE_RELEASE -> {
                        robot.mouseMove(r.x() + dx, r.y() + dy);
                        int mask = awtButtonMask(r.code());
                        if (mask != 0) { robot.mouseRelease(mask); pressedButtons.remove(mask); }
                    }
                    case MOUSE_WHEEL -> {
                        robot.mouseMove(r.x() + dx, r.y() + dy);
                        robot.mouseWheel(r.wheel());
                    }
                }
            }
            System.out.println(stopReplay ? "回放已中断" : "回放完成");
        } catch (InterruptedException e) {
            System.out.println("回放已中断");
            Thread.currentThread().interrupt();
        } finally {
            pressedButtons.forEach(robot::mouseRelease);
            pressedKeys.forEach(robot::keyRelease);
            state = State.IDLE;
        }
    }

    /**
     * JNativeHook 按钮编号（1=左，2=右，3=中）与 AWT（1=左，2=中，3=右）不一致，右键/中键需互换。
     */
    private static int awtButtonMask(int nativeButton) {
        int awtButton = switch (nativeButton) {
            case 1 -> 1;
            case 2 -> 3;
            case 3 -> 2;
            default -> nativeButton; // 侧键 4/5，是否生效取决于平台
        };
        try {
            return java.awt.event.InputEvent.getMaskForButton(awtButton);
        } catch (IllegalArgumentException e) {
            return 0;
        }
    }

    private static Point currentMouse() {
        PointerInfo info = MouseInfo.getPointerInfo();
        return info != null ? info.getLocation() : new Point(0, 0);
    }

    private static void beep(int times) {
        for (int i = 0; i < times; i++) {
            Toolkit.getDefaultToolkit().beep();
            try { Thread.sleep(120); } catch (InterruptedException ignored) { }
        }
    }

    // ---------- JNativeHook VC_* -> AWT VK_* 键码映射 ----------
    private static final Map<Integer, Integer> VC_TO_VK = buildKeyMap();

    private static Map<Integer, Integer> buildKeyMap() {
        Map<Integer, Integer> m = new HashMap<>();
        // 字母与数字：VC 码不是 ASCII，必须逐个映射
        int[] vcLetters = {
                NativeKeyEvent.VC_A, NativeKeyEvent.VC_B, NativeKeyEvent.VC_C, NativeKeyEvent.VC_D,
                NativeKeyEvent.VC_E, NativeKeyEvent.VC_F, NativeKeyEvent.VC_G, NativeKeyEvent.VC_H,
                NativeKeyEvent.VC_I, NativeKeyEvent.VC_J, NativeKeyEvent.VC_K, NativeKeyEvent.VC_L,
                NativeKeyEvent.VC_M, NativeKeyEvent.VC_N, NativeKeyEvent.VC_O, NativeKeyEvent.VC_P,
                NativeKeyEvent.VC_Q, NativeKeyEvent.VC_R, NativeKeyEvent.VC_S, NativeKeyEvent.VC_T,
                NativeKeyEvent.VC_U, NativeKeyEvent.VC_V, NativeKeyEvent.VC_W, NativeKeyEvent.VC_X,
                NativeKeyEvent.VC_Y, NativeKeyEvent.VC_Z};
        for (int i = 0; i < 26; i++) m.put(vcLetters[i], KeyEvent.VK_A + i);

        int[] vcDigits = {
                NativeKeyEvent.VC_0, NativeKeyEvent.VC_1, NativeKeyEvent.VC_2, NativeKeyEvent.VC_3,
                NativeKeyEvent.VC_4, NativeKeyEvent.VC_5, NativeKeyEvent.VC_6, NativeKeyEvent.VC_7,
                NativeKeyEvent.VC_8, NativeKeyEvent.VC_9};
        for (int i = 0; i < 10; i++) m.put(vcDigits[i], KeyEvent.VK_0 + i);

        int[] vcF = {
                NativeKeyEvent.VC_F1, NativeKeyEvent.VC_F2, NativeKeyEvent.VC_F3, NativeKeyEvent.VC_F4,
                NativeKeyEvent.VC_F5, NativeKeyEvent.VC_F6, NativeKeyEvent.VC_F7, NativeKeyEvent.VC_F8,
                NativeKeyEvent.VC_F9, NativeKeyEvent.VC_F10, NativeKeyEvent.VC_F11, NativeKeyEvent.VC_F12,
                NativeKeyEvent.VC_F13, NativeKeyEvent.VC_F14, NativeKeyEvent.VC_F15, NativeKeyEvent.VC_F16,
                NativeKeyEvent.VC_F17, NativeKeyEvent.VC_F18, NativeKeyEvent.VC_F19, NativeKeyEvent.VC_F20,
                NativeKeyEvent.VC_F21, NativeKeyEvent.VC_F22, NativeKeyEvent.VC_F23, NativeKeyEvent.VC_F24};
        for (int i = 0; i < vcF.length; i++) m.put(vcF[i], KeyEvent.VK_F1 + i);

        m.put(NativeKeyEvent.VC_ESCAPE, KeyEvent.VK_ESCAPE);
        m.put(NativeKeyEvent.VC_BACKQUOTE, KeyEvent.VK_BACK_QUOTE);
        m.put(NativeKeyEvent.VC_MINUS, KeyEvent.VK_MINUS);
        m.put(NativeKeyEvent.VC_EQUALS, KeyEvent.VK_EQUALS);
        m.put(NativeKeyEvent.VC_BACKSPACE, KeyEvent.VK_BACK_SPACE);
        m.put(NativeKeyEvent.VC_TAB, KeyEvent.VK_TAB);
        m.put(NativeKeyEvent.VC_CAPS_LOCK, KeyEvent.VK_CAPS_LOCK);
        m.put(NativeKeyEvent.VC_OPEN_BRACKET, KeyEvent.VK_OPEN_BRACKET);
        m.put(NativeKeyEvent.VC_CLOSE_BRACKET, KeyEvent.VK_CLOSE_BRACKET);
        m.put(NativeKeyEvent.VC_BACK_SLASH, KeyEvent.VK_BACK_SLASH);
        m.put(NativeKeyEvent.VC_SEMICOLON, KeyEvent.VK_SEMICOLON);
        m.put(NativeKeyEvent.VC_QUOTE, KeyEvent.VK_QUOTE);
        m.put(NativeKeyEvent.VC_ENTER, KeyEvent.VK_ENTER);
        m.put(NativeKeyEvent.VC_COMMA, KeyEvent.VK_COMMA);
        m.put(NativeKeyEvent.VC_PERIOD, KeyEvent.VK_PERIOD);
        m.put(NativeKeyEvent.VC_SLASH, KeyEvent.VK_SLASH);
        m.put(NativeKeyEvent.VC_SPACE, KeyEvent.VK_SPACE);
        m.put(NativeKeyEvent.VC_PRINTSCREEN, KeyEvent.VK_PRINTSCREEN);
        m.put(NativeKeyEvent.VC_SCROLL_LOCK, KeyEvent.VK_SCROLL_LOCK);
        m.put(NativeKeyEvent.VC_PAUSE, KeyEvent.VK_PAUSE);
        m.put(NativeKeyEvent.VC_INSERT, KeyEvent.VK_INSERT);
        m.put(NativeKeyEvent.VC_DELETE, KeyEvent.VK_DELETE);
        m.put(NativeKeyEvent.VC_HOME, KeyEvent.VK_HOME);
        m.put(NativeKeyEvent.VC_END, KeyEvent.VK_END);
        m.put(NativeKeyEvent.VC_PAGE_UP, KeyEvent.VK_PAGE_UP);
        m.put(NativeKeyEvent.VC_PAGE_DOWN, KeyEvent.VK_PAGE_DOWN);
        m.put(NativeKeyEvent.VC_UP, KeyEvent.VK_UP);
        m.put(NativeKeyEvent.VC_LEFT, KeyEvent.VK_LEFT);
        m.put(NativeKeyEvent.VC_RIGHT, KeyEvent.VK_RIGHT);
        m.put(NativeKeyEvent.VC_DOWN, KeyEvent.VK_DOWN);
        m.put(NativeKeyEvent.VC_NUM_LOCK, KeyEvent.VK_NUM_LOCK);
        // 修饰键不区分左右（AWT/Robot 层面也基本无法区分）
        m.put(NativeKeyEvent.VC_SHIFT, KeyEvent.VK_SHIFT);
        m.put(NativeKeyEvent.VC_CONTROL, KeyEvent.VK_CONTROL);
        m.put(NativeKeyEvent.VC_ALT, KeyEvent.VK_ALT);
        m.put(NativeKeyEvent.VC_META, KeyEvent.VK_META);          // Windows / Command 键
        m.put(NativeKeyEvent.VC_CONTEXT_MENU, KeyEvent.VK_CONTEXT_MENU);
        return Map.copyOf(m);
    }
}
