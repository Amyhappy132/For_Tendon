package com.example.tendonai.ble;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.UUID;

/**
 * ESP32-C3（双 MPU6050 关节姿态）设备的 BLE 协议层。
 *
 * 本文件里的 UUID、帧结构、字节序必须与固件完全一致。
 *
 * <pre>
 * 数据帧（ESP32 -> App，NOTIFY，64 字节，全部 little-endian）
 *   [0]      = 0xAA                      同步头
 *   [1..16]  = q0      4 × float32 LE   近端(参考)传感器绝对姿态 (x,y,z,w)
 *   [17..32] = q1      4 × float32 LE   远端(关节)传感器绝对姿态 (x,y,z,w)
 *   [33..48] = qJoint  4 × float32 LE   关节相对姿态（已扣中立姿态）
 *   [49..52] = jointDeg  float32 LE     关节角(度)，= qJoint 的主旋转角
 *   [53..54] = frame counter uint16 LE  每帧 +1
 *   [55..58] = roll      float32 LE     近端传感器 roll(度)  —— 前臂侧偏
 *   [59..62] = pitch     float32 LE     近端传感器 pitch(度) —— 前臂俯仰
 *   [63]     = CRC8 = 第 1~54 字节之和 mod 256（不含头，也不含 roll/pitch）
 *
 *   ⚠ 长度变了：v1 是 56 字节（CRC 在 [55]），v2 是 64 字节（CRC 在 [63]）。
 *     本类两种都能解析：先按 64 字节校验，不通过再退回 56 字节。
 *
 * 指令帧（App -> ESP32，WRITE 到 INS 特征，12 字节）
 *   [0]      = 0xBB
 *   [1..4]   = 32 个 bool 组成的位掩码 uint32 LE
 *   [5..8]   = 振动时长 uint32 LE（整数毫秒；固件注释写 float，实际按 uint32 读）
 *   [9..10]  = 保留（填 0）
 *   [11]     = CRC8（sum[0..10]）
 *
 * 理疗设置帧（App -> ESP32，WRITE 到同一个 INS 特征，16 字节）
 *   [0]      = 0xBC
 *   [1]      = flags：bit0 热敷开 / bit1 热敷关 / bit2 开始振动会话 / bit3 停止振动
 *   [2]      = 目标温度 °C（0 = 不修改）
 *   [3..4]   = 脉冲时长 ms uint16 LE（0 = 不修改）
 *   [5..6]   = 会话时长 s  uint16 LE（0 = 10 分钟）
 *   [7..8]   = 脉冲间隔 s  uint16 LE（0 = 保持上次）
 *   [9..14]  = 保留
 *   [15]     = CRC8（sum[0..14]）
 *
 * 加热状态帧（ESP32 -> App，NOTIFY 到 ABCE 特征，14 字节，1Hz）
 *   [0..3]   = 实测温度 float32 LE（无效/未安装时为 NaN）
 *   [4..7]   = 目标温度 float32 LE
 *   [8..11]  = 实际占空比 float32 LE
 *   [12]     = 状态枚举（见 HeaterStatus.STATE_*）
 *   [13]     = CRC8（sum[0..12]）
 *
 * 姿势提醒设置帧（App -> ESP32，WRITE 到 INS 特征，16 字节）
 *   [0]      = 0xBD
 *   [1]      = flags：bit0 开启 / bit1 关闭 / bit2 清零提醒次数
 *   [2]      = 阈值 °（15~60，0 = 不修改）
 *   [3]      = 持续秒数（2~60，0 = 不修改）
 *   [4..5]   = 提醒脉冲 ms uint16 LE（200~3000，0 = 不修改）
 *   [6..14]  = 保留
 *   [15]     = CRC8（sum[0..14]）
 *
 * 姿势提醒状态帧（ESP32 -> App，NOTIFY 到 ABCF 特征，16 字节，1Hz）
 *   [0]      = flags：bit0 已开启 / bit1 当前超限 / bit2 本次已提醒 / bit3 理疗会话中
 *   [1]      = 阈值 °
 *   [2]      = 持续时间设定（s）
 *   [3]      = 本次上电以来的提醒次数
 *   [4..5]   = 当前已持续 ms uint16 LE
 *   [6..7]   = 提醒脉冲 ms uint16 LE
 *   [8..11]  = 当前关节角 float32 LE
 *   [12..14] = 保留
 *   [15]     = CRC8（sum[0..14]）
 *
 * 校准（App -> ESP32，WRITE 到 DATA 特征，1 字节）
 *   value[0] == 0x01  →  固件把当前 qRel 记为关节零位
 * </pre>
 */
public final class BleProtocol {

    private BleProtocol() { }

    // ============================================================
    // UUID（必须与固件一致）
    // ============================================================

    public static final String DEVICE_NAME = "ESP32-C3";

    public static final UUID SERVICE_UUID =
            UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b");

    /** 数据特征：READ | WRITE | NOTIFY，64 字节姿态帧 + 校准指令。 */
    public static final UUID DATA_UUID =
            UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8");

    /**
     * 指令特征：固件写的是 16 位短 UUID "ABCD"，NimBLE 会展开为
     * 0000ABCD-0000-1000-8000-00805F9B34FB。Android 的 UUID.fromString
     * 不接受 "ABCD"，所以这里直接写展开后的完整形式。
     */
    public static final UUID INS_UUID =
            UUID.fromString("0000ABCD-0000-1000-8000-00805F9B34FB");

    /**
     * 加热状态特征：固件声明的 16 位短 UUID "ABCE"，展开形式同 INS。
     * 只读 + NOTIFY，1Hz 推 14 字节（温度/目标/占空比/状态）。
     */
    public static final UUID HEATER_UUID =
            UUID.fromString("0000ABCE-0000-1000-8000-00805F9B34FB");

    /**
     * 姿势提醒状态特征：固件声明的 16 位短 UUID "ABCF"。
     * 只读 + NOTIFY，1Hz 推 16 字节（开关/阈值/已持续/提醒次数/当前角度）。
     */
    public static final UUID ALERT_UUID =
            UUID.fromString("0000ABCF-0000-1000-8000-00805F9B34FB");

    /** Client Characteristic Configuration Descriptor (0x2902)，用于开启 NOTIFY。 */
    public static final UUID CCCD_UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /**
     * 64 字节帧 + 3 字节 ATT 头 → MTU 至少 67。
     * 直接请求 517（BLE 上限），由固件侧决定协商结果；不够时靠 FrameAssembler 拼包。
     */
    public static final int REQUEST_MTU = 517;

    // ============================================================
    // 帧常量
    // ============================================================

    /** v2 帧长（带 roll/pitch）。 */
    public static final int FRAME_LEN = 64;
    /** v1 帧长（无 roll/pitch），仍兼容。 */
    public static final int FRAME_LEN_LEGACY = 56;

    public static final byte FRAME_HEADER = (byte) 0xAA;

    /** CRC 覆盖范围：[1, 54]，两种帧长一致。 */
    private static final int CRC_FROM = 1;
    private static final int CRC_TO = 54;

    private static final int OFFSET_ROLL = 55;
    private static final int OFFSET_PITCH = 59;
    private static final int OFFSET_CRC_V2 = 63;
    private static final int OFFSET_CRC_V1 = 55;

    /** 0xBE 开启后的原始 IMU 扩展帧长（前 64 字节与基础帧完全相同）。 */
    public static final int FRAME_LEN_EXT = 112;
    private static final int OFFSET_RAW_IMU = 64;
    private static final int OFFSET_CRC_EXT = 111;

    public static final int  CMD_LEN    = 12;
    public static final byte CMD_HEADER = (byte) 0xBB;

    /** 指令位掩码：固件 switch(i) 里 case 1 触发振动，即第 1 位（值 0x02）。 */
    public static final int CMD_BIT_VIBRATE = 1 << 1;

    // ============================================================
    // 数据帧解析
    // ============================================================

    /** 一帧解析结果；不可变，便于跨线程传递。 */
    public static final class ImuFrame {
        public final float[] q0;        // 近端绝对姿态 (x,y,z,w)
        public final float[] q1;        // 远端绝对姿态 (x,y,z,w)
        public final float[] qJoint;    // 关节相对姿态（渲染直接用这个）
        public final float jointDeg;    // 关节角，度
        /** 前臂侧偏（roll），度；v1 帧为 0。 */
        public final float roll;
        /** 前臂俯仰（pitch），度；v1 帧为 0。 */
        public final float pitch;
        public final int    frameCounter;
        public final long   receivedAtMs;
        /** 该帧是否带 roll/pitch（v2）。 */
        public final boolean hasPosture;
        /** 原始三轴加速度/陀螺（m/s²、rad/s）；仅 0xBE 开启扩展帧后非 null。 */
        public final float[] rawAcc0;
        public final float[] rawGyro0;
        public final float[] rawAcc1;
        public final float[] rawGyro1;

        public ImuFrame(float[] q0, float[] q1, float[] qJoint,
                        float jointDeg, int frameCounter) {
            this(q0, q1, qJoint, jointDeg, 0f, 0f, frameCounter, false,
                    null, null, null, null);
        }

        public ImuFrame(float[] q0, float[] q1, float[] qJoint, float jointDeg,
                        float roll, float pitch, int frameCounter, boolean hasPosture) {
            this(q0, q1, qJoint, jointDeg, roll, pitch, frameCounter, hasPosture,
                    null, null, null, null);
        }

        public ImuFrame(float[] q0, float[] q1, float[] qJoint, float jointDeg,
                        float roll, float pitch, int frameCounter, boolean hasPosture,
                        float[] rawAcc0, float[] rawGyro0, float[] rawAcc1, float[] rawGyro1) {
            this.q0 = q0;
            this.q1 = q1;
            this.qJoint = qJoint;
            this.jointDeg = jointDeg;
            this.roll = roll;
            this.pitch = pitch;
            this.frameCounter = frameCounter;
            this.hasPosture = hasPosture;
            this.rawAcc0 = rawAcc0;
            this.rawGyro0 = rawGyro0;
            this.rawAcc1 = rawAcc1;
            this.rawGyro1 = rawGyro1;
            this.receivedAtMs = System.currentTimeMillis();
        }

        /** 手腕姿态角文案，例如「32.4°」。 */
        public String postureText() {
            return String.format(Locale.getDefault(), "%.1f°", jointDeg);
        }
    }

    /** CRC8 = byte[1..54] 之和 mod 256。 */
    private static int crcOf(byte[] data) {
        int sum = 0;
        for (int i = CRC_FROM; i <= CRC_TO; i++) sum = (sum + (data[i] & 0xFF)) & 0xFF;
        return sum;
    }

    /**
     * 解析单帧（长度必须正好是一帧，或多出尾巴时取前 64 字节）。
     *
     * @return 解析成功返回 ImuFrame；头错误 / 长度不足 / CRC 不符返回 null
     *         （静默丢帧，与固件「没用就丢」的策略一致）。
     */
    public static ImuFrame parse(byte[] data) {
        return parse(data, data == null ? 0 : data.length);
    }

    private static ImuFrame parse(byte[] data, int len) {
        if (data == null || len < FRAME_LEN_LEGACY) return null;
        if (data[0] != FRAME_HEADER) return null;

        final int crc = crcOf(data);

        if (len >= FRAME_LEN && (data[OFFSET_CRC_V2] & 0xFF) == crc) {
            boolean ext = len >= FRAME_LEN_EXT;
            if (ext) {
                int crcExt = 0;
                for (int i = OFFSET_RAW_IMU; i < OFFSET_CRC_EXT; i++) {
                    crcExt = (crcExt + (data[i] & 0xFF)) & 0xFF;
                }
                if ((data[OFFSET_CRC_EXT] & 0xFF) != crcExt) return null;
            }
            return decode(data, true, ext);
        }
        if ((data[OFFSET_CRC_V1] & 0xFF) == crc) {
            return decode(data, false, false);
        }
        return null;
    }

    private static ImuFrame decode(byte[] data, boolean v2, boolean ext) {
        // 1 + 16(q0) + 16(q1) + 16(qJoint) + 4(jointDeg) + 2(counter) = 55
        ByteBuffer bb = ByteBuffer.wrap(data, 1, CRC_TO).order(ByteOrder.LITTLE_ENDIAN);
        float[] q0     = readQuat(bb);
        float[] q1     = readQuat(bb);
        float[] qJoint = readQuat(bb);
        float jointDeg = bb.getFloat();
        int counter    = bb.getShort() & 0xFFFF;

        float roll = 0f, pitch = 0f;
        if (v2) {
            roll  = readFloatLE(data, OFFSET_ROLL);
            pitch = readFloatLE(data, OFFSET_PITCH);
            // roll/pitch 不参与 CRC，必须自己判有效性，否则坏值会污染姿态评估。
            // 注意：这两个字段是「相对中立姿态的偏差」，手腕大幅翻转时 pitch 会超过
            // ±90°（不可能像绝对姿态那样夹在 ±90 内），所以这里放宽到 ±180，
            // 否则一旦手臂抬过肩，整帧会被当成坏帧丢掉，界面就“数据停了”。
            if (!Float.isFinite(roll) || !Float.isFinite(pitch)) return null;
            if (Math.abs(roll) > 180f || Math.abs(pitch) > 180f) return null;
        }

        // 丢弃明显被毒化的数值（无线干扰 / 半帧）
        if (!Float.isFinite(jointDeg) || Math.abs(jointDeg) > 360f) return null;
        if (!isFiniteQuat(q0) || !isFiniteQuat(q1) || !isFiniteQuat(qJoint)) return null;

        float[] acc0 = null, gyro0 = null, acc1 = null, gyro1 = null;
        if (ext) {
            acc0  = readVec3(data, OFFSET_RAW_IMU);
            gyro0 = readVec3(data, OFFSET_RAW_IMU + 12);
            acc1  = readVec3(data, OFFSET_RAW_IMU + 24);
            gyro1 = readVec3(data, OFFSET_RAW_IMU + 36);
            if (acc0 == null || gyro0 == null || acc1 == null || gyro1 == null) return null;
        }
        return new ImuFrame(q0, q1, qJoint, jointDeg, roll, pitch, counter, v2,
                acc0, gyro0, acc1, gyro1);
    }

    private static float[] readVec3(byte[] data, int off) {
        float[] v = {readFloatLE(data, off), readFloatLE(data, off + 4), readFloatLE(data, off + 8)};
        for (float f : v) if (!Float.isFinite(f) || Math.abs(f) > 100f) return null;
        return v;
    }

    private static float readFloatLE(byte[] data, int off) {
        int bits = (data[off] & 0xFF)
                | ((data[off + 1] & 0xFF) << 8)
                | ((data[off + 2] & 0xFF) << 16)
                | ((data[off + 3] & 0xFF) << 24);
        return Float.intBitsToFloat(bits);
    }

    private static float[] readQuat(ByteBuffer bb) {
        return new float[] { bb.getFloat(), bb.getFloat(), bb.getFloat(), bb.getFloat() };
    }

    private static boolean isFiniteQuat(float[] q) {
        return Float.isFinite(q[0]) && Float.isFinite(q[1])
                && Float.isFinite(q[2]) && Float.isFinite(q[3]);
    }

    /**
     * 本地协议自检：按固件 sendFrame() 的布局造一帧，再走一遍完整解析链。
     *
     * <p>用于区分「App 协议层坏了」和「硬件没发包」。自检不过说明编译进 APK 的协议
     * 与固件版本不一致；自检过但设备仍无数据，问题就在订阅/广播/传感器侧。
     */
    public static boolean selfTest() {
        byte[] f = new byte[FRAME_LEN];
        f[0] = FRAME_HEADER;
        float[] q = { 0f, 0f, 0f, 1f };
        int off = 1;
        for (int i = 0; i < 3; i++) {
            for (float v : q) {
                int bits = Float.floatToIntBits(v);
                f[off] = (byte) bits;
                f[off + 1] = (byte) (bits >> 8);
                f[off + 2] = (byte) (bits >> 16);
                f[off + 3] = (byte) (bits >> 24);
                off += 4;
            }
        }
        int degBits = Float.floatToIntBits(23.5f);
        f[49] = (byte) degBits; f[50] = (byte) (degBits >> 8);
        f[51] = (byte) (degBits >> 16); f[52] = (byte) (degBits >> 24);
        f[53] = 7; f[54] = 0;
        int rollBits = Float.floatToIntBits(3.25f);
        f[55] = (byte) rollBits; f[56] = (byte) (rollBits >> 8);
        f[57] = (byte) (rollBits >> 16); f[58] = (byte) (rollBits >> 24);
        int pitchBits = Float.floatToIntBits(-1.5f);
        f[59] = (byte) pitchBits; f[60] = (byte) (pitchBits >> 8);
        f[61] = (byte) (pitchBits >> 16); f[62] = (byte) (pitchBits >> 24);
        int crc = 0;
        for (int i = CRC_FROM; i <= CRC_TO; i++) crc = (crc + (f[i] & 0xFF)) & 0xFF;
        f[OFFSET_CRC_V2] = (byte) crc;

        ImuFrame frame = parse(f);
        if (frame == null || frame.frameCounter != 7 || Math.abs(frame.jointDeg - 23.5f) > 0.01f) {
            return false;
        }
        FrameAssembler asm = new FrameAssembler();
        for (int i = 0; i < FRAME_LEN; i += 20) {
            asm.feed(java.util.Arrays.copyOfRange(f, i, Math.min(i + 20, FRAME_LEN)));
        }
        ImuFrame joined = asm.next();
        return joined != null && joined.frameCounter == 7;
    }

    // ============================================================
    // 分包重组
    // ============================================================

    /**
     * 把 NOTIFY 收到的字节流拼回整帧。
     *
     * 为什么需要：64 字节帧要 MTU ≥ 67 才能一次发完。若协商到的 MTU 偏小
     * （部分手机封顶 100/247，或固件没调 setMTU 就停在 23），协议栈会把一帧
     * 拆成多个 NOTIFY 回调，Android 收到的就是 20/51 字节的碎片。直接丢给
     * parse() 会全部判为「长度不足」，界面上就是一直 0 帧。
     *
     * 用法：
     * <pre>
     *   asm.feed(chunk);
     *   ImuFrame f;
     *   while ((f = asm.next()) != null) { ... }
     * </pre>
     */
    public static final class FrameAssembler {
        private static final int CAP = 512;
        private byte[] buf = new byte[CAP];
        private int len;

        public void reset() {
            len = 0;
        }

        /** 当前还攒着多少字节没凑成整帧（诊断用）。 */
        public synchronized int buffered() {
            return len;
        }

        public synchronized void feed(byte[] chunk) {
            if (chunk == null || chunk.length == 0) return;
            if (len + chunk.length > CAP) len = 0;      // 溢出说明流已经乱了，丢掉重来
            if (len + chunk.length > buf.length) {
                byte[] bigger = new byte[Math.min(CAP, Math.max(buf.length * 2, len + chunk.length))];
                System.arraycopy(buf, 0, bigger, 0, len);
                buf = bigger;
            }
            System.arraycopy(chunk, 0, buf, len, chunk.length);
            len += chunk.length;
        }

        /** 取下一整帧；数据还不够时返回 null（剩余字节保留到下次）。 */
        public synchronized ImuFrame next() {
            while (len > 0) {
                // 1) 对齐到同步头
                int start = 0;
                while (start < len && buf[start] != FRAME_HEADER) start++;
                if (start > 0) {
                    System.arraycopy(buf, start, buf, 0, len - start);
                    len -= start;
                }
                if (len < FRAME_LEN_LEGACY) return null;

                // 2) CRC 只覆盖 1~54，两种帧长一样，先算出期望值
                int crc = crcOf(buf);

                // 3) 优先按 64 字节（v2）判定
                if (len >= FRAME_LEN && (buf[OFFSET_CRC_V2] & 0xFF) == crc) {
                    ImuFrame f = parse(buf, FRAME_LEN);
                    if (f != null) {
                        consume(FRAME_LEN);
                        return f;
                    }
                }
                // 4) 再按 56 字节（v1）判定
                //    只有在「缓冲区已经够长、且第 56 字节正好是下一帧的同步头」时才认，
                //    否则 64 字节帧被拆包后，恰好凑到 56~63 字节时有一定概率（1/256）
                //    被误判成旧协议帧：那会把半帧当整帧吃掉，后面连续几帧都错位。
                if (len >= FRAME_LEN && buf[FRAME_LEN_LEGACY] == FRAME_HEADER
                        && (buf[OFFSET_CRC_V1] & 0xFF) == crc) {
                    ImuFrame f = parse(buf, FRAME_LEN_LEGACY);
                    if (f != null) {
                        consume(FRAME_LEN_LEGACY);
                        return f;
                    }
                }
                // 5) 都不是：可能是半帧（等更多数据），也可能是脏字节（丢 1 字节重找）
                if (len >= FRAME_LEN) {
                    consume(1);
                    continue;
                }
                return null;
            }
            return null;
        }

        private void consume(int n) {
            if (n >= len) {
                len = 0;
                return;
            }
            System.arraycopy(buf, n, buf, 0, len - n);
            len -= n;
        }
    }

    // ============================================================
    // 指令帧构造
    // ============================================================

    /** 校准指令：写 0x01 到 DATA 特征。 */
    public static byte[] calibrationCommand() {
        return new byte[] { 0x01 };
    }

    /**
     * 构造 12 字节 0xBB 指令帧。
     *
     * @param commandBits 32 位指令掩码（如 CMD_BIT_VIBRATE）
     * @param vibrationMs 振动时长，整数毫秒（固件按 uint32_t 读取）
     */
    public static byte[] buildCommandFrame(int commandBits, int vibrationMs) {
        byte[] f = new byte[CMD_LEN];
        f[0] = CMD_HEADER;
        putU32LE(f, 1, commandBits);
        putU32LE(f, 5, Math.max(0, vibrationMs));
        f[9]  = 0;   // 保留
        f[10] = 0;   // 保留
        int crc = 0;
        for (int i = 0; i < 11; i++) crc = (crc + (f[i] & 0xFF)) & 0xFF;
        f[11] = (byte) crc;
        return f;
    }

    /** 便捷方法：触发一次振动提醒。 */
    public static byte[] vibrationCommand(int durationMs) {
        return buildCommandFrame(CMD_BIT_VIBRATE, durationMs);
    }

    // ============================================================
    // 理疗设置帧（0xBC）
    // ============================================================

    public static final int  THERAPY_LEN    = 16;
    public static final byte THERAPY_HEADER = (byte) 0xBC;

    public static final int TH_HEAT_ON  = 0x01;
    public static final int TH_HEAT_OFF = 0x02;
    public static final int TH_SESSION  = 0x04;
    public static final int TH_STOP     = 0x08;

    /** 固件侧的硬限制，App 只在这里做一次预夹，真正的钳位在固件。 */
    public static final int PULSE_MIN_MS = 50;
    public static final int PULSE_MAX_MS = 5000;
    public static final int SESSION_MAX_S = 1200;
    public static final int INTERVAL_MIN_S = 2;

    /**
     * 构造 16 字节 0xBC 理疗帧。
     *
     * @param flags       TH_HEAT_ON / TH_HEAT_OFF / TH_SESSION / TH_STOP 的组合
     * @param targetC     目标温度（°C），0 表示沿用设备当前设定
     * @param pulseMs     每次振动脉冲长度（ms），0 表示不修改
     * @param sessionSec  会话总时长（s），0 表示设备默认 10 分钟
     * @param intervalSec 脉冲间隔（s），0 表示不修改
     */
    public static byte[] therapyFrame(int flags, int targetC,
                                      int pulseMs, int sessionSec, int intervalSec) {
        byte[] f = new byte[THERAPY_LEN];
        f[0] = THERAPY_HEADER;
        f[1] = (byte) (flags & 0xFF);
        f[2] = (byte) (Math.max(0, Math.min(100, targetC)));
        putU16LE(f, 3, clamp(pulseMs, 0, PULSE_MAX_MS));
        putU16LE(f, 5, clamp(sessionSec, 0, SESSION_MAX_S));
        putU16LE(f, 7, clamp(intervalSec, 0, 60));

        int crc = 0;
        for (int i = 0; i < 15; i++) crc = (crc + (f[i] & 0xFF)) & 0xFF;
        f[15] = (byte) crc;
        return f;
    }

    private static int clamp(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    // ============================================================
    // 姿势提醒设置帧（0xBD）
    // ============================================================

    public static final int  ALERT_LEN    = 16;
    public static final byte ALERT_HEADER = (byte) 0xBD;

    public static final int AL_ON          = 0x01;
    public static final int AL_OFF         = 0x02;
    public static final int AL_RESET_COUNT = 0x04;

    /** 与固件 AlertConfig.h 的允许范围一致，这里只做一次预夹。 */
    public static final int ALERT_THRESHOLD_MIN = 15;
    public static final int ALERT_THRESHOLD_MAX = 60;
    public static final int ALERT_HOLD_MIN_S    = 2;
    public static final int ALERT_HOLD_MAX_S    = 60;
    public static final int ALERT_PULSE_MIN_MS  = 200;
    public static final int ALERT_PULSE_MAX_MS  = 3000;

    /**
     * 构造 16 字节 0xBD 姿势提醒设置帧。
     *
     * <p>每次都是「全量下发」：阈值 / 持续 / 脉冲都带上，装置端不需要记住
     * 「哪一项是 0 表示不修改」的上下文，App 重装后也不会继承一份旧参数。
     */
    public static byte[] alertFrame(boolean enabled, int thresholdDeg,
                                    int holdSec, int pulseMs, boolean resetCount) {
        byte[] f = new byte[ALERT_LEN];
        f[0] = ALERT_HEADER;
        f[1] = (byte) ((enabled ? AL_ON : AL_OFF) | (resetCount ? AL_RESET_COUNT : 0));
        f[2] = (byte) clamp(thresholdDeg, ALERT_THRESHOLD_MIN, ALERT_THRESHOLD_MAX);
        f[3] = (byte) clamp(holdSec, ALERT_HOLD_MIN_S, ALERT_HOLD_MAX_S);
        putU16LE(f, 4, clamp(pulseMs, ALERT_PULSE_MIN_MS, ALERT_PULSE_MAX_MS));

        int crc = 0;
        for (int i = 0; i < 15; i++) crc = (crc + (f[i] & 0xFF)) & 0xFF;
        f[15] = (byte) crc;
        return f;
    }

    private static void putU16LE(byte[] dst, int offset, int value) {
        dst[offset]     = (byte) (value & 0xFF);
        dst[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    }

    // ============================================================
    // 加热状态（0xABCE，14 字节）
    // ============================================================

    /** 与固件 Heater::State 一一对应，数值不能改。 */
    public static final int STATE_OFF          = 0;
    public static final int STATE_HEATING      = 1;
    public static final int STATE_HOLDING      = 2;
    public static final int STATE_OVERTEMP     = 3;
    public static final int STATE_SENSOR_FAULT = 4;
    public static final int STATE_INEFFECTIVE  = 5;
    public static final int STATE_WATCHDOG     = 6;
    public static final int STATE_NO_NTC       = 7;
    public static final int STATE_BENCH        = 8;

    public static final class HeaterStatus {
        /** 实测温度；NaN 表示设备没有可信读数（NTC 未安装 / 断线）。 */
        public final float tempC;
        public final float targetC;
        public final float duty;
        public final int state;
        public final long receivedAtMs;

        HeaterStatus(float tempC, float targetC, float duty, int state) {
            this.tempC = tempC;
            this.targetC = targetC;
            this.duty = duty;
            this.state = state;
            this.receivedAtMs = System.currentTimeMillis();
        }

        public boolean hasTemperature() {
            return !Float.isNaN(tempC) && Float.isFinite(tempC);
        }

        /** 设备是否具备热敷能力（NTC 在位、没在故障锁死）。 */
        public boolean heatAvailable() {
            return state == STATE_OFF || state == STATE_HEATING || state == STATE_HOLDING;
        }

        public boolean isHeating() {
            return state == STATE_HEATING || state == STATE_HOLDING;
        }

        /** 面向用户的中文状态文案。 */
        public String stateText() {
            switch (state) {
                case STATE_OFF:          return "已关闭";
                case STATE_HEATING:      return "正在升温";
                case STATE_HOLDING:      return "恒温中";
                case STATE_OVERTEMP:     return "超温保护";
                case STATE_SENSOR_FAULT: return "温度传感器异常";
                case STATE_INEFFECTIVE:  return "加热无效";
                case STATE_WATCHDOG:     return "已安全切断";
                case STATE_NO_NTC:       return "未检测到温度探头";
                case STATE_BENCH:        return "产线测试模式";
                default:                 return "未知状态";
            }
        }
    }

    /** 解析 14 字节加热状态帧；长度/CRC/数值不合法返回 null。 */
    public static HeaterStatus parseHeaterStatus(byte[] d) {
        if (d == null || d.length < 14) return null;

        int crc = 0;
        for (int i = 0; i < 13; i++) crc = (crc + (d[i] & 0xFF)) & 0xFF;
        if ((d[13] & 0xFF) != crc) return null;

        float t  = readFloatLE(d, 0);
        float tg = readFloatLE(d, 4);
        float du = readFloatLE(d, 8);

        // 占空比 / 目标温度必须是有限值；温度允许 NaN（表示探头无效）
        if (!Float.isFinite(tg) || !Float.isFinite(du)) return null;
        if (tg < 0f || tg > 100f) return null;
        if (du < -0.01f || du > 1.01f) return null;
        if (Float.isInfinite(t)) return null;

        int st = d[12] & 0xFF;
        if (st > STATE_BENCH) st = STATE_OFF;
        return new HeaterStatus(t, tg, du, st);
    }

    /** 判断特征 UUID 是否是加热状态特征。 */
    public static boolean isHeaterCharacteristic(UUID uuid) {
        if (uuid == null) return false;
        if (HEATER_UUID.equals(uuid)) return true;
        return uuid.toString().toLowerCase(Locale.ROOT).startsWith("0000abce-");
    }

    // ============================================================
    // 姿势提醒状态（0xABCF，16 字节）
    // ============================================================

    public static final int AL_FLAG_ON       = 0x01;
    public static final int AL_FLAG_HIGH     = 0x02;
    public static final int AL_FLAG_NOTIFIED = 0x04;
    public static final int AL_FLAG_SESSION  = 0x08;

    /** ABCF [12] 设备事件码（发完即清，App 每 1Hz 读到非 0 即视为一次事件）。 */
    public static final int EVENT_NONE             = 0;
    public static final int EVENT_POSTURE_VIBRATE  = 1;
    public static final int EVENT_HEATER_CHANGED   = 2;
    public static final int EVENT_CALIBRATED       = 3;
    public static final int EVENT_NTC_MISSING      = 4;
    public static final int EVENT_I2C_FAILURES     = 5;
    public static final int EVENT_THERAPY_SESSION  = 6;
    public static final int EVENT_MANUAL_VIBRATE   = 7;
    public static final int EVENT_LOW_BATTERY      = 8;

    /** 事件码的中文解释，供诊断弹窗与上报使用。 */
    public static String eventLabel(int code) {
        switch (code) {
            case EVENT_POSTURE_VIBRATE: return "姿势提醒振动";
            case EVENT_HEATER_CHANGED:  return "热敷状态变化";
            case EVENT_CALIBRATED:      return "姿态校准完成";
            case EVENT_NTC_MISSING:     return "温度探头未安装/断线";
            case EVENT_I2C_FAILURES:    return "I2C 传感器通信失败";
            case EVENT_THERAPY_SESSION: return "理疗振动会话";
            case EVENT_MANUAL_VIBRATE:  return "手动振动";
            case EVENT_LOW_BATTERY:     return "低电量告警";
            default: return "无";
        }
    }

    /** 装置上报的姿势提醒状态。数值全部来自装置，App 不自己算。 */
    public static final class AlertStatus {
        public final boolean enabled;
        /** 当前是否处于超限姿势（已在计时）。 */
        public final boolean highRisk;
        /** 本次持续里是否已经震过一次。 */
        public final boolean notified;
        /** 理疗振动会话进行中（此时装置不会叠加姿势提醒）。 */
        public final boolean sessionActive;

        public final int thresholdDeg;
        public final int holdSec;
        /** 本次上电以来的提醒次数。 */
        public final int count;
        public final int holdMs;
        public final int pulseMs;
        /** 当前关节角（°，带符号）。 */
        public final float jointDeg;
        public final long receivedAtMs;
        /** ABCF [12..14]：最近一次设备事件码、电量百分比（255=未知）、I2C 连续失败计数。 */
        public final int eventCode;
        public final int batteryPct;
        public final int i2cFailures;

        AlertStatus(int flags, int thresholdDeg, int holdSec, int count,
                    int holdMs, int pulseMs, float jointDeg) {
            this(flags, thresholdDeg, holdSec, count, holdMs, pulseMs, jointDeg, 0, 255, 0);
        }

        AlertStatus(int flags, int thresholdDeg, int holdSec, int count,
                    int holdMs, int pulseMs, float jointDeg,
                    int eventCode, int batteryPct, int i2cFailures) {
            this.enabled       = (flags & AL_FLAG_ON) != 0;
            this.highRisk      = (flags & AL_FLAG_HIGH) != 0;
            this.notified      = (flags & AL_FLAG_NOTIFIED) != 0;
            this.sessionActive = (flags & AL_FLAG_SESSION) != 0;
            this.thresholdDeg  = thresholdDeg;
            this.holdSec       = holdSec;
            this.count         = count;
            this.holdMs        = holdMs;
            this.pulseMs       = pulseMs;
            this.jointDeg      = jointDeg;
            this.eventCode     = eventCode;
            this.batteryPct    = batteryPct;
            this.i2cFailures   = i2cFailures;
            this.receivedAtMs  = System.currentTimeMillis();
        }

        public float holdSeconds() {
            return holdMs / 1000f;
        }

        /** 已持续时长占设定阈值的比例（0~1）。 */
        public float holdProgress() {
            if (holdSec <= 0) return 0f;
            float p = holdSeconds() / holdSec;
            return p < 0f ? 0f : (p > 1f ? 1f : p);
        }
    }

    /**
     * 解析 16 字节姿势提醒状态帧。
     * 长度 / CRC / 数值不合法返回 null（宁可不显示，也不显示错的角度）。
     */
    public static AlertStatus parseAlertStatus(byte[] d) {
        if (d == null || d.length < ALERT_LEN) return null;

        int crc = 0;
        for (int i = 0; i < 15; i++) crc = (crc + (d[i] & 0xFF)) & 0xFF;
        if ((d[15] & 0xFF) != crc) return null;

        int flags = d[0] & 0xFF;
        int th    = d[1] & 0xFF;
        int holdS = d[2] & 0xFF;
        int count = d[3] & 0xFF;
        int hold  = (d[4] & 0xFF) | ((d[5] & 0xFF) << 8);
        int pulse = (d[6] & 0xFF) | ((d[7] & 0xFF) << 8);
        float deg = readFloatLE(d, 8);
        int eventCode  = d[12] & 0xFF;
        int batteryPct = d[13] & 0xFF;
        int i2cFailures = d[14] & 0xFF;

        if (!Float.isFinite(deg) || Math.abs(deg) > 180f) return null;
        if (th > 90 || holdS > 120 || pulse > 5000) return null;

        return new AlertStatus(flags, th, holdS, count, hold, pulse, deg,
                eventCode, batteryPct, i2cFailures);
    }

    public static final int DIAG_LEN = 16;
    public static final byte DIAG_HEADER = (byte) 0xBE;

    /** 0xBE 诊断设置帧：控制固件是否发送 112 字节原始 IMU 扩展帧。 */
    public static byte[] diagnosticsFrame(boolean enableRawImu) {
        byte[] f = new byte[DIAG_LEN];
        f[0] = DIAG_HEADER;
        f[1] = (byte) (enableRawImu ? 0x01 : 0x02);
        int crc = 0;
        for (int i = 0; i < 15; i++) crc = (crc + (f[i] & 0xFF)) & 0xFF;
        f[15] = (byte) crc;
        return f;
    }

    public static boolean isAlertCharacteristic(UUID uuid) {
        if (uuid == null) return false;
        if (ALERT_UUID.equals(uuid)) return true;
        return uuid.toString().toLowerCase(Locale.ROOT).startsWith("0000abcf-");
    }

    private static void putU32LE(byte[] dst, int offset, int value) {
        dst[offset]     = (byte) (value & 0xFF);
        dst[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        dst[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        dst[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    /**
     * 判断某个特征 UUID 是否就是固件的 INS 特征。
     * 兼容部分 NimBLE 版本把 "ABCD" 暴露成短形式 / 不同大小写的情况。
     */
    public static boolean isInsCharacteristic(UUID uuid) {
        if (uuid == null) return false;
        if (INS_UUID.equals(uuid)) return true;
        String s = uuid.toString().toLowerCase(Locale.ROOT);
        return s.startsWith("0000abcd-");
    }
}
