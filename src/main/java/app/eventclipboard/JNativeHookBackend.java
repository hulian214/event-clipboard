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
import java.awt.event.KeyEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Windows / macOS / Linux X11 后端：JNativeHook 全局监听 + Robot 回放。
 * 坐标为屏幕绝对像素，支持绝对（F9）与相对（F10）两种回放。
 */
public class JNativeHookBackend implements InputBackend,
        NativeKeyListener, NativeMouseInputListener, NativeMouseWheelListener {

    private final Robot robot;
    private Listener listener;

    public JNativeHookBackend() throws AWTException {
        robot = new Robot();
        robot.setAutoDelay(0);
        robot.setAutoWaitForIdle(false);
    }

    @Override
    public String name() {
        return "JNativeHook + Robot（绝对坐标）";
    }

    @Override
    public boolean relativeOnly() {
        return false;
    }

    @Override
    public Point cursorPosition() {
        PointerInfo info = MouseInfo.getPointerInfo();
        return info != null ? info.getLocation() : new Point(0, 0);
    }

    @Override
    public void start(Listener listener) throws NativeHookException {
        this.listener = listener;
        Logger logger = Logger.getLogger(GlobalScreen.class.getPackage().getName());
        logger.setLevel(Level.WARNING);
        logger.setUseParentHandlers(false);

        GlobalScreen.registerNativeHook();
        GlobalScreen.addNativeKeyListener(this);
        GlobalScreen.addNativeMouseListener(this);
        GlobalScreen.addNativeMouseMotionListener(this);
        GlobalScreen.addNativeMouseWheelListener(this);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { GlobalScreen.unregisterNativeHook(); } catch (NativeHookException ignored) { }
        }));
    }

    // ---------- 捕获：键盘 ----------
    @Override
    public void nativeKeyPressed(NativeKeyEvent e) {
        int fKey = hotkeyOf(e.getKeyCode());
        if (fKey != 0) listener.hotkeyPressed(fKey);
        else listener.key(e.getKeyCode(), true);
    }

    @Override
    public void nativeKeyReleased(NativeKeyEvent e) {
        int fKey = hotkeyOf(e.getKeyCode());
        if (fKey != 0) listener.hotkeyReleased(fKey);
        else listener.key(e.getKeyCode(), false);
    }

    // nativeKeyTyped 不转发：press/release 已足够，typed 会导致重复输入

    private static int hotkeyOf(int vc) {
        return switch (vc) {
            case NativeKeyEvent.VC_F8 -> 8;
            case NativeKeyEvent.VC_F9 -> 9;
            case NativeKeyEvent.VC_F10 -> 10;
            case NativeKeyEvent.VC_F12 -> 12;
            default -> 0;
        };
    }

    // ---------- 捕获：鼠标 ----------
    // JNativeHook 按钮编号 1=左 2=右 3=中，与归一化约定一致，直接透传
    @Override
    public void nativeMousePressed(NativeMouseEvent e) {
        listener.mouseButton(e.getButton(), true, e.getX(), e.getY());
    }

    @Override
    public void nativeMouseReleased(NativeMouseEvent e) {
        listener.mouseButton(e.getButton(), false, e.getX(), e.getY());
    }

    // nativeMouseClicked 不转发：press + release 已完整表达一次点击

    @Override
    public void nativeMouseMoved(NativeMouseEvent e) {
        listener.mouseMove(e.getX(), e.getY());
    }

    @Override
    public void nativeMouseDragged(NativeMouseEvent e) {
        listener.mouseMove(e.getX(), e.getY());
    }

    @Override
    public void nativeMouseWheelMoved(NativeMouseWheelEvent e) {
        // Robot 只支持垂直滚轮，水平滚轮事件跳过
        if (e.getWheelDirection() == NativeMouseWheelEvent.WHEEL_HORIZONTAL_DIRECTION) return;
        listener.mouseWheel(e.getX(), e.getY(), e.getWheelRotation());
    }

    // ---------- 回放 ----------
    @Override
    public ReplayDevice replayDevice() {
        return new ReplayDevice() {
            @Override
            public void key(int code, boolean pressed) {
                Integer vk = VC_TO_VK.get(code);
                if (vk == null) {
                    if (pressed) System.out.println("跳过无法映射的键：VC=" + code);
                    return;
                }
                if (pressed) robot.keyPress(vk);
                else robot.keyRelease(vk);
            }

            @Override
            public void moveTo(int x, int y, int dx, int dy) {
                robot.mouseMove(x + dx, y + dy);
            }

            @Override
            public void button(int button, boolean pressed, int x, int y, int dx, int dy) {
                robot.mouseMove(x + dx, y + dy);
                int mask = awtButtonMask(button);
                if (mask == 0) return;
                if (pressed) robot.mousePress(mask);
                else robot.mouseRelease(mask);
            }

            @Override
            public void wheel(int x, int y, int rotation, int dx, int dy) {
                robot.mouseMove(x + dx, y + dy);
                robot.mouseWheel(rotation);
            }
        };
    }

    /**
     * 归一化按钮编号（1=左，2=右，3=中）与 AWT（1=左，2=中，3=右）不一致，右键/中键需互换。
     */
    private static int awtButtonMask(int button) {
        int awtButton = switch (button) {
            case 1 -> 1;
            case 2 -> 3;
            case 3 -> 2;
            default -> button; // 侧键 4/5，是否生效取决于平台
        };
        try {
            return java.awt.event.InputEvent.getMaskForButton(awtButton);
        } catch (IllegalArgumentException e) {
            return 0;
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
