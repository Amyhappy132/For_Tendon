# 此目录已归档，请勿修改

这份固件是合并前的旧版（拆成 `config.h` / `Mpu6050.h` / `Mahony.h` / `Quat.h` / `Vibration.h` / `BleLink.h` 多文件）。

当前固件已重写为单文件自包含版本（961 行，NimBLE 直连），维护位置：

```
../../hardware/
```

改固件请去 `hardware/`：编译 `pio run`，协议见 `hardware/docs/PROTOCOL.md`。
保留本目录只为对照老实现与历史提交，不要在这里修 bug，否则两边会继续分叉。
