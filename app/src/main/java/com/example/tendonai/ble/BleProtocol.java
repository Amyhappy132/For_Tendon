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

        public ImuFrame(float[] q0, float[] q1, float[] qJoint,
                        float jointDeg, int frameCounter) {
            this(q0, q1, qJoint, jointDeg, 0f, 0f, frameCounter, false);
        }

        public ImuFrame(float[] q0, float[] q1, float[] qJoint, float jointDeg,
                        float roll, float pitch, int frameCounter, boolean hasPosture) {
            this.q0 = q0;
            this.q1 = q1;
            this.qJoint = qJoint;
            this.jointDeg = jointDeg;
            this.roll = roll;
            this.pitch = pitch;
            this.frameCounter = frameCounter;
            this.hasPosture = hasPosture;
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
            return decode(data, true);
        }
        if ((data[OFFSET_CRC_V1] & 0xFF) == crc) {
            return decode(data, false);
        }
        return null;
    }

    private static ImuFrame decode(byte[] data, boolean v2) {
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

        return new ImuFrame(q0, q1, qJoint, jointDeg, roll, pitch, counter, v2);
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
