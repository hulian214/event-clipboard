package app.eventclipboard;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;

import java.awt.Point;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Linux Wayland 后端：绕到合成器之下的内核输入层。
 *
 * <p>Wayland 出于安全设计，禁止普通应用全局监听输入或向其他窗口合成输入，
 * 且没有跨合成器的统一协议能补齐这两件事（GlobalShortcuts 门户只能做快捷键，
 * RemoteDesktop 门户只能注入且要弹窗授权，都无法"录制全部事件"）。
 * 因此这里直接使用内核输入子系统，与 ydotool / keyd 同一条路线：
 *
 * <ul>
 *   <li><b>捕获</b>：读取 evdev 设备 {@code /dev/input/event*}。事件在到达
 *       合成器之前就被我们看到，所以 GNOME / KDE / sway / Hyprland 通用，
 *       快捷键也全局有效。</li>
 *   <li><b>回放</b>：通过 {@code /dev/uinput} 创建虚拟键盘+鼠标设备，
 *       合成器会把它当作真实硬件处理。</li>
 * </ul>
 *
 * <p>代价与限制：
 * <ul>
 *   <li>需要权限：用户加入 {@code input} 组（读 evdev），并给 {@code /dev/uinput}
 *       一条 udev 规则。见仓库 {@code scripts/setup-wayland.sh}。
 *       注意 input 组意味着本用户的所有进程都能读全部击键，这是实打实的安全让渡。</li>
 *   <li>拿不到光标绝对位置（Wayland 不提供），鼠标坐标只能记录为相对录制
 *       起点的偏移，回放为相对移动，F9 与 F10 行为一致。</li>
 *   <li>录到的是原始相对位移，回放时还会再过一遍合成器的指针加速，
 *       轨迹会有偏差；把鼠标加速设为 flat（无加速）可显著提高还原度。</li>
 *   <li>触摸板走 EV_ABS 绝对坐标，暂不支持录制其移动；外接鼠标不受影响。</li>
 * </ul>
 */
public class LinuxEvdevBackend implements InputBackend {

    // ---- linux/input-event-codes.h ----
    private static final int EV_SYN = 0x00, EV_KEY = 0x01, EV_REL = 0x02, EV_ABS = 0x03;
    private static final int SYN_REPORT = 0;
    private static final int KEY_A = 30;
    private static final int KEY_F8 = 66, KEY_F9 = 67, KEY_F10 = 68, KEY_F12 = 88;
    private static final int KEY_MAX = 0x2ff;
    private static final int BTN_LEFT = 0x110, BTN_RIGHT = 0x111, BTN_MIDDLE = 0x112,
            BTN_SIDE = 0x113, BTN_EXTRA = 0x114, BTN_TOUCH = 0x14a;
    private static final int REL_X = 0x00, REL_Y = 0x01, REL_HWHEEL = 0x06, REL_WHEEL = 0x08;

    // ---- fcntl.h ----
    private static final int O_RDONLY = 0, O_WRONLY = 1, O_NONBLOCK = 04000;

    private static final String VIRTUAL_NAME = "event-clipboard-virtual";
    /** 64 位系统上 struct input_event 的大小：timeval(16) + type(2) + code(2) + value(4)。 */
    private static final int EVENT_SIZE = 24;

    /** libc 最小子集。ioctl 是变参函数，JNA 支持以 Object... 传递。 */
    interface LibC extends Library {
        int open(String path, int flags, Object... mode); // JNA 变参必须是 Object...

        long read(int fd, Pointer buf, long count);

        long write(int fd, Pointer buf, long count);

        int ioctl(int fd, long request, Object... args);

        int close(int fd);
    }

    private static final LibC C = Native.load("c", LibC.class);

    /** _IOC(dir, type, nr, size)，与内核 asm-generic/ioctl.h 一致。 */
    private static long ioc(int dir, int type, int nr, int size) {
        return ((long) dir << 30) | ((long) size << 16) | ((long) type << 8) | nr;
    }

    private static final int IOC_NONE = 0, IOC_WRITE = 1, IOC_READ = 2;

    private Listener listener;
    private UinputDevice uinput;

    /** 多个设备线程的事件在此串行化，避免键盘/鼠标事件交错乱序。 */
    private final Object dispatchLock = new Object();
    /** 虚拟光标：相对录制起点的累计偏移（录制开始时由核心层语义归零，见 mouseMove 注释）。 */
    private int virtualX, virtualY;
    private boolean pendingMove;

    private final Set<String> openDevices = ConcurrentHashMap.newKeySet();
    private final Set<String> warnedTouchpads = ConcurrentHashMap.newKeySet();
    private volatile boolean foundKeyboard, foundMouse;

    @Override
    public String name() {
        return "Linux evdev + uinput（Wayland，相对坐标）";
    }

    @Override
    public boolean relativeOnly() {
        return true;
    }

    @Override
    public Point cursorPosition() {
        return new Point(0, 0); // Wayland 下无法得知，相对模式不需要
    }

    @Override
    public void start(Listener listener) throws Exception {
        this.listener = listener;

        uinput = new UinputDevice(); // 先建虚拟设备，权限问题尽早暴露

        scanDevices();
        if (!foundKeyboard) {
            throw new IllegalStateException("""
                    没有找到可读的键盘设备（/dev/input/event*）。
                    多半是权限问题：请先运行 scripts/setup-wayland.sh，
                    把当前用户加入 input 组，然后注销重新登录再试。""");
        }
        if (!foundMouse) {
            System.out.println("警告：没有找到可读的鼠标设备，只能录制键盘事件。");
        }

        // 热插拔：周期性扫描新插入的键盘/鼠标
        Thread scanner = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(3_000);
                    scanDevices();
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "evdev-scanner");
        scanner.setDaemon(true);
        scanner.start();

        // 给合成器/libinput 一点时间识别刚创建的虚拟设备
        Thread.sleep(300);
    }

    // ---------- 设备发现 ----------
    private void scanDevices() {
        File[] files = new File("/dev/input").listFiles(
                (dir, name) -> name.matches("event\\d+"));
        if (files == null) return;
        Arrays.sort(files);
        for (File f : files) {
            if (openDevices.contains(f.getPath())) continue;
            tryOpenDevice(f);
        }
    }

    private void tryOpenDevice(File file) {
        int fd = C.open(file.getPath(), O_RDONLY);
        if (fd < 0) return; // 无权限或已消失，静默跳过（启动时统一报错）
        try {
            String name = deviceName(fd);
            if (VIRTUAL_NAME.equals(name)) { // 不捕获自己回放的事件
                C.close(fd);
                return;
            }
            boolean[] evBits = capabilityBits(fd, 0, 0x20);          // EVIOCGBIT(0)
            boolean[] keyBits = capabilityBits(fd, EV_KEY, KEY_MAX + 1);
            boolean[] relBits = capabilityBits(fd, EV_REL, 0x10);

            boolean isKeyboard = evBits[EV_KEY] && keyBits[KEY_A] && keyBits[KEY_F8];
            boolean isMouse = evBits[EV_REL] && relBits[REL_X] && keyBits[BTN_LEFT];
            boolean isTouchpad = evBits[EV_ABS] && keyBits[BTN_TOUCH] && !relBits[REL_X];

            if (isTouchpad && warnedTouchpads.add(file.getPath())) {
                System.out.println("提示：检测到触摸板「" + name + "」，暂不支持录制触摸板移动（外接鼠标正常）。");
            }
            if (!isKeyboard && !isMouse) {
                C.close(fd);
                return;
            }
            foundKeyboard |= isKeyboard;
            foundMouse |= isMouse;
            openDevices.add(file.getPath());
            System.out.println("捕获设备：" + file.getPath() + "「" + name + "」"
                    + (isKeyboard ? " [键盘]" : "") + (isMouse ? " [鼠标]" : ""));
            Thread reader = new Thread(() -> readLoop(file.getPath(), fd), "evdev-" + file.getName());
            reader.setDaemon(true);
            reader.start();
        } catch (RuntimeException e) {
            C.close(fd);
        }
    }

    private String deviceName(int fd) {
        Memory buf = new Memory(256);
        int rc = C.ioctl(fd, ioc(IOC_READ, 'E', 0x06, 256), buf); // EVIOCGNAME(256)
        if (rc < 0) return "?";
        byte[] bytes = buf.getByteArray(0, Math.min(rc, 255));
        int len = 0;
        while (len < bytes.length && bytes[len] != 0) len++;
        return new String(bytes, 0, len, StandardCharsets.UTF_8);
    }

    /** EVIOCGBIT(ev, len)：读取某类事件的能力位图。 */
    private boolean[] capabilityBits(int fd, int ev, int count) {
        int bytes = (count + 7) / 8;
        Memory buf = new Memory(bytes);
        buf.clear();
        boolean[] bits = new boolean[count];
        if (C.ioctl(fd, ioc(IOC_READ, 'E', 0x20 + ev, bytes), buf) < 0) return bits;
        byte[] raw = buf.getByteArray(0, bytes);
        for (int i = 0; i < count; i++) {
            bits[i] = (raw[i / 8] >> (i % 8) & 1) != 0;
        }
        return bits;
    }

    // ---------- 事件读取与分发 ----------
    private void readLoop(String path, int fd) {
        Memory buf = new Memory(EVENT_SIZE * 64);
        byte[] carry = new byte[0];
        try {
            while (true) {
                long n = C.read(fd, buf, buf.size());
                if (n <= 0) break; // 设备拔出或出错，交给扫描线程重新发现
                byte[] chunk = buf.getByteArray(0, (int) n);
                byte[] data = new byte[carry.length + chunk.length];
                System.arraycopy(carry, 0, data, 0, carry.length);
                System.arraycopy(chunk, 0, data, carry.length, chunk.length);

                int offset = 0;
                while (data.length - offset >= EVENT_SIZE) {
                    int type = u16(data, offset + 16);
                    int code = u16(data, offset + 18);
                    int value = i32(data, offset + 20);
                    synchronized (dispatchLock) {
                        dispatch(type, code, value);
                    }
                    offset += EVENT_SIZE;
                }
                carry = Arrays.copyOfRange(data, offset, data.length);
            }
        } finally {
            openDevices.remove(path);
            C.close(fd);
        }
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | (b[off + 1] & 0xff) << 8;
    }

    private static int i32(byte[] b, int off) {
        return (b[off] & 0xff) | (b[off + 1] & 0xff) << 8
                | (b[off + 2] & 0xff) << 16 | b[off + 3] << 24;
    }

    private void dispatch(int type, int code, int value) {
        switch (type) {
            case EV_KEY -> {
                if (code >= BTN_LEFT && code <= BTN_EXTRA) {
                    if (value == 2) return; // 按钮无重复语义
                    listener.mouseButton(code - BTN_LEFT + 1, value == 1, virtualX, virtualY);
                } else if (code == KEY_F8 || code == KEY_F9 || code == KEY_F10 || code == KEY_F12) {
                    int fKey = switch (code) {
                        case KEY_F8 -> 8;
                        case KEY_F9 -> 9;
                        case KEY_F10 -> 10;
                        default -> 12;
                    };
                    if (value == 1) listener.hotkeyPressed(fKey);
                    else if (value == 0) listener.hotkeyReleased(fKey);
                    // value==2 长按重复：忽略，核心层另有过滤
                } else {
                    listener.key(code, value != 0); // value: 1=按下 0=松开 2=长按重复
                }
            }
            case EV_REL -> {
                switch (code) {
                    case REL_X -> { virtualX += value; pendingMove = true; }
                    case REL_Y -> { virtualY += value; pendingMove = true; }
                    // evdev: REL_WHEEL 正=向上；归一化约定正=向下，故取反
                    case REL_WHEEL -> listener.mouseWheel(virtualX, virtualY, -value);
                    default -> { /* REL_HWHEEL 等忽略 */ }
                }
            }
            case EV_SYN -> {
                if (code == SYN_REPORT && pendingMove) {
                    pendingMove = false;
                    listener.mouseMove(virtualX, virtualY);
                }
            }
            default -> { }
        }
    }

    /**
     * 核心层开始录制时调用：把虚拟光标归零，
     * 之后录到的坐标即相对录制起点的偏移。
     */
    @Override
    public void onRecordingStart() {
        synchronized (dispatchLock) {
            virtualX = 0;
            virtualY = 0;
            pendingMove = false;
        }
    }

    @Override
    public ReplayDevice replayDevice() {
        return uinput;
    }

    // ---------- uinput 虚拟设备（回放） ----------
    private class UinputDevice implements ReplayDevice {
        private final int fd;
        private int lastX, lastY;
        private final Set<Integer> pressedKeys = new HashSet<>();

        UinputDevice() {
            fd = C.open("/dev/uinput", O_WRONLY | O_NONBLOCK);
            if (fd < 0) {
                throw new IllegalStateException("""
                        无法打开 /dev/uinput（errno=%d）。
                        请先运行 scripts/setup-wayland.sh 安装 udev 规则并加入 input 组，
                        然后注销重新登录再试。""".formatted(Native.getLastError()));
            }
            // 声明能力：键盘全部键码 + 鼠标按钮 + 相对移动/滚轮
            ioctlOrThrow(ioc(IOC_WRITE, 'U', 100, 4), EV_KEY);   // UI_SET_EVBIT
            ioctlOrThrow(ioc(IOC_WRITE, 'U', 100, 4), EV_REL);
            for (int code = 1; code <= KEY_MAX; code++) {
                C.ioctl(fd, ioc(IOC_WRITE, 'U', 101, 4), code);  // UI_SET_KEYBIT
            }
            for (int code : new int[]{REL_X, REL_Y, REL_WHEEL, REL_HWHEEL}) {
                ioctlOrThrow(ioc(IOC_WRITE, 'U', 102, 4), code); // UI_SET_RELBIT
            }

            // struct uinput_setup { input_id id; char name[80]; __u32 ff_effects_max; } 共 92 字节
            Memory setup = new Memory(92);
            setup.clear();
            setup.setShort(0, (short) 0x03);   // bustype = BUS_USB
            setup.setShort(2, (short) 0x1234); // vendor
            setup.setShort(4, (short) 0x5678); // product
            setup.setShort(6, (short) 1);      // version
            byte[] name = VIRTUAL_NAME.getBytes(StandardCharsets.UTF_8);
            setup.write(8, name, 0, Math.min(name.length, 79));
            ioctlOrThrow(ioc(IOC_WRITE, 'U', 3, 92), setup);     // UI_DEV_SETUP
            ioctlOrThrow(ioc(IOC_NONE, 'U', 1, 0));              // UI_DEV_CREATE

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                C.ioctl(fd, ioc(IOC_NONE, 'U', 2, 0));           // UI_DEV_DESTROY
                C.close(fd);
            }));
        }

        private void ioctlOrThrow(long request, Object... args) {
            if (C.ioctl(fd, request, args) < 0) {
                throw new IllegalStateException(
                        "uinput ioctl 失败，errno=" + Native.getLastError());
            }
        }

        private synchronized void emit(int type, int code, int value) {
            Memory event = new Memory(EVENT_SIZE);
            event.clear(); // timeval 置零，内核会填当前时间
            event.setShort(16, (short) type);
            event.setShort(18, (short) code);
            event.setInt(20, value);
            C.write(fd, event, EVENT_SIZE);
        }

        private void sync() {
            emit(EV_SYN, SYN_REPORT, 0);
        }

        @Override
        public void beginReplay() {
            lastX = 0;
            lastY = 0;
            pressedKeys.clear();
        }

        @Override
        public synchronized void key(int code, boolean pressed) {
            int value;
            if (pressed) {
                value = pressedKeys.add(code) ? 1 : 2; // 已按住再报按下 = 长按重复
            } else {
                pressedKeys.remove(code);
                value = 0;
            }
            emit(EV_KEY, code, value);
            sync();
        }

        @Override
        public synchronized void moveTo(int x, int y, int dx, int dy) {
            // 坐标是相对录制起点的偏移，回放只需发出与上一位置的差值；
            // dx/dy 平移量在相对模式下恒为 0，忽略。
            if (x != lastX) emit(EV_REL, REL_X, x - lastX);
            if (y != lastY) emit(EV_REL, REL_Y, y - lastY);
            if (x != lastX || y != lastY) sync();
            lastX = x;
            lastY = y;
        }

        @Override
        public void button(int button, boolean pressed, int x, int y, int dx, int dy) {
            moveTo(x, y, dx, dy);
            synchronized (this) {
                emit(EV_KEY, BTN_LEFT + button - 1, pressed ? 1 : 0);
                sync();
            }
        }

        @Override
        public void wheel(int x, int y, int rotation, int dx, int dy) {
            moveTo(x, y, dx, dy);
            synchronized (this) {
                emit(EV_REL, REL_WHEEL, -rotation); // 归一化正=向下，evdev 正=向上
                sync();
            }
        }
    }
}
