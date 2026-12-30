package app.eventclipboard;

import java.awt.Point;

/**
 * 输入后端抽象：负责"从系统捕获事件"和"向系统合成事件"两件事。
 *
 * <ul>
 *   <li>{@link JNativeHookBackend}：Windows / macOS / Linux X11。
 *       JNativeHook 全局监听 + {@code java.awt.Robot} 回放，坐标为屏幕绝对像素。</li>
 *   <li>{@link LinuxEvdevBackend}：Linux Wayland（也适用于 X11）。
 *       Wayland 出于安全设计禁止应用全局监听和合成输入，任何合成器协议都无法
 *       完整实现本工具，所以绕到合成器之下的内核输入层：用 evdev
 *       （{@code /dev/input/event*}）捕获，用 uinput 虚拟设备回放。
 *       代价是拿不到光标的绝对位置，坐标只能是相对录制起点的偏移。</li>
 * </ul>
 *
 * 归一化约定（两个后端共同遵守，核心状态机只认这一套）：
 * <ul>
 *   <li>快捷键用功能键编号表示：8 / 9 / 10 / 12。</li>
 *   <li>鼠标按钮：1=左键，2=右键，3=中键，4=侧键后退，5=侧键前进。</li>
 *   <li>滚轮 rotation：正数=向下滚，负数=向上滚（与 AWT 一致）。</li>
 *   <li>键盘 code 是后端私有的键码（JNativeHook 的 VC_* 或 Linux 的 KEY_*），
 *       录制和回放必须使用同一后端，核心层不解释它。</li>
 * </ul>
 */
public interface InputBackend {

    /** 后端名称，用于启动日志。 */
    String name();

    /**
     * 是否只能相对坐标回放。Wayland 下无法得知光标绝对位置，
     * 录制的坐标是相对录制起点的偏移，F9 与 F10 行为一致。
     */
    boolean relativeOnly();

    /** 当前光标位置；拿不到时返回 (0,0)（相对模式下不影响正确性）。 */
    Point cursorPosition();

    /** 开始全局捕获，事件通过 listener 回调。捕获线程由后端自己管理。 */
    void start(Listener listener) throws Exception;

    /** 回放时合成事件的设备。 */
    ReplayDevice replayDevice();

    /** 开始录制时通知后端（如相对坐标后端需要把虚拟光标归零）。 */
    default void onRecordingStart() { }

    interface Listener {
        /** 功能键按下（8/9/10/12），长按重复事件由核心层过滤。 */
        void hotkeyPressed(int fKey);

        void hotkeyReleased(int fKey);

        /** 普通键盘按键。长按重复以 pressed=true 的重复回调表示。 */
        void key(int code, boolean pressed);

        void mouseMove(int x, int y);

        void mouseButton(int button, boolean pressed, int x, int y);

        void mouseWheel(int x, int y, int rotation);
    }

    interface ReplayDevice {
        /** 每次回放开始前调用，重置内部状态（如相对坐标的上一位置）。 */
        default void beginReplay() { }

        void key(int code, boolean pressed);

        /** 移动到录制坐标 (x,y)；(dx,dy) 是相对回放的平移量，相对后端可忽略。 */
        void moveTo(int x, int y, int dx, int dy);

        void button(int button, boolean pressed, int x, int y, int dx, int dy);

        void wheel(int x, int y, int rotation, int dx, int dy);
    }
}
