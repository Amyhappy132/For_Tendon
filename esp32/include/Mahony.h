#pragma once
/* ============================================================================
 * Mahony.h — Mahony 互补滤波姿态解算
 *
 * 输入：陀螺（°/s）+ 加速度（g），输出：绝对姿态四元数 (x,y,z,w)。
 * 每颗 MPU6050 各跑一个实例，二者互不影响。
 *
 * 选择 Mahony 而不是 Madgwick：只用加速度做重力观测，没有磁力计，
 * 参数少、飞控/可穿戴里最常用；Kp/Ki 在 config.h 里可调。
 * ==========================================================================*/
#include <Arduino.h>
#include <math.h>
#include "Quat.h"

struct MahonyAhrs {
    float q[4]        = {0.0f, 0.0f, 0.0f, 1.0f};
    float integral[3] = {0.0f, 0.0f, 0.0f};
    bool  initialized = false;

    /** 用第一帧加速度直接定初始姿态，避免上电后要几秒才收敛。 */
    void resetFromAccel(const float accelG[3]) {
        const float n = sqrtf(accelG[0] * accelG[0] + accelG[1] * accelG[1] +
                              accelG[2] * accelG[2]);
        if (n < 0.1f) { quat::identity(q); initialized = false; return; }

        const float ax = accelG[0] / n;
        const float ay = accelG[1] / n;
        const float az = accelG[2] / n;

        // 把机体 z 轴转到重力方向 (0,0,1) 的最短弧：
        // q = (v1 × v2, 1 + v1·v2)，v1 = (0,0,1)
        float qq[4] = {-ay, ax, 0.0f, 1.0f + az};

        // 传感器倒置时 1+az → 0，退化，用 180° 绕 x 轴兜底
        if (quat::norm(qq) < 1e-3f) { qq[0] = 1.0f; qq[1] = 0.0f; qq[2] = 0.0f; qq[3] = 0.0f; }

        quat::normalize(qq);
        for (int i = 0; i < 4; ++i) q[i] = qq[i];
        integral[0] = integral[1] = integral[2] = 0.0f;
        initialized = true;
    }

    /**
     * @param gyroDps  已扣零偏的角速度，单位 °/s
     * @param accelG   加速度，单位 g
     * @param dt       秒
     */
    void update(const float gyroDps[3], const float accelG[3], float dt,
                float kp, float ki) {
        if (dt <= 0.0f) return;
        if (!initialized) { resetFromAccel(accelG); return; }

        float gx = gyroDps[0] * (float)DEG_TO_RAD;
        float gy = gyroDps[1] * (float)DEG_TO_RAD;
        float gz = gyroDps[2] * (float)DEG_TO_RAD;

        const float an = sqrtf(accelG[0] * accelG[0] + accelG[1] * accelG[1] +
                               accelG[2] * accelG[2]);
        // 模长明显偏离 1g 说明在加速/晃动，这一帧不修正姿态，只积分陀螺
        const bool trustAccel = (an > 0.5f) && (fabsf(an - 1.0f) < 0.3f);

        if (trustAccel) {
            const float ax = accelG[0] / an;
            const float ay = accelG[1] / an;
            const float az = accelG[2] / an;

            // 当前姿态下"重力应该指向哪"，即旋转矩阵 R(q) 的第三行
            // （q 为 body→world，重力在机体系 = Rᵀ·(0,0,1)）
            const float vx = 2.0f * (q[0] * q[2] + q[3] * q[1]);
            const float vy = 2.0f * (q[1] * q[2] - q[3] * q[0]);
            const float vz = q[3] * q[3] - q[0] * q[0] - q[1] * q[1] + q[2] * q[2];

            // 误差 = 估计重力方向 × 实测重力方向
            // ⚠ 注意这里是 v×a，不是常见的 a×v：a×v 对应的是 q 为 world→body 的
            //   写法（x-io 那套），照抄过来会让姿态收敛到反向，角度看着对、方向全反。
            const float ex = vy * az - vz * ay;
            const float ey = vz * ax - vx * az;
            const float ez = vx * ay - vy * ax;

            // 积分项（消除陀螺慢漂），限幅防积分饱和
            integral[0] += ki * ex * dt;
            integral[1] += ki * ey * dt;
            integral[2] += ki * ez * dt;
            for (int i = 0; i < 3; ++i) {
                if (integral[i] >  0.30f) integral[i] =  0.30f;
                if (integral[i] < -0.30f) integral[i] = -0.30f;
            }

            gx += kp * ex + integral[0];
            gy += kp * ey + integral[1];
            gz += kp * ez + integral[2];
        }

        // q += 0.5 * q ⊗ (0, ω)
        const float omega[4] = {gx, gy, gz, 0.0f};
        float dq[4];
        quat::mul(q, omega, dq);
        q[0] += 0.5f * dq[0] * dt;
        q[1] += 0.5f * dq[1] * dt;
        q[2] += 0.5f * dq[2] * dt;
        q[3] += 0.5f * dq[3] * dt;
        quat::normalize(q);
    }
};
