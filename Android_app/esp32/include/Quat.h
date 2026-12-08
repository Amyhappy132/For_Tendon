#pragma once
/* ============================================================================
 * Quat.h — 四元数小工具
 *
 * 统一约定：q[4] = {x, y, z, w}
 * 与 App 端帧格式一致（BLE 帧里 q0/q1/qJoint 就是按 x,y,z,w 连续发的），
 * 这样 pushFrame() 可以直接 memcpy，不需要任何重排。
 * ==========================================================================*/
#include <math.h>

namespace quat {

inline void identity(float q[4]) {
    q[0] = 0.0f; q[1] = 0.0f; q[2] = 0.0f; q[3] = 1.0f;
}

/** out = a ⊗ b（先转 a 再转 b 的复合），out 可以和 a/b 是同一块内存。 */
inline void mul(const float a[4], const float b[4], float out[4]) {
    const float x = a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1];
    const float y = a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0];
    const float z = a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3];
    const float w = a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2];
    out[0] = x; out[1] = y; out[2] = z; out[3] = w;
}

/** 共轭 = 逆（单位四元数） */
inline void conj(const float q[4], float out[4]) {
    out[0] = -q[0];
    out[1] = -q[1];
    out[2] = -q[2];
    out[3] =  q[3];
}

inline float norm(const float q[4]) {
    return sqrtf(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
}

inline void normalize(float q[4]) {
    const float n = norm(q);
    if (n < 1e-6f) { identity(q); return; }
    const float inv = 1.0f / n;
    q[0] *= inv; q[1] *= inv; q[2] *= inv; q[3] *= inv;
}

/** 旋转角（度），取最短弧，范围 0~180。 */
inline float angleDeg(const float q[4]) {
    float w = q[3];
    if (w < 0.0f) w = -w;
    if (w > 1.0f) w = 1.0f;
    return 2.0f * acosf(w) * (180.0f / (float)M_PI);
}

}  // namespace quat
