# -*- mode: python ; coding: utf-8 -*-
"""
WristGuard 打包配置（目录版，推荐）

产物：dist/WristGuard/WristGuard.exe + 同目录运行时文件
优点：启动快（无需每次解压），便于排查问题；整个文件夹可整体拷贝运行。

构建命令（在项目根目录）：
    .venv\\Scripts\\python.exe -m PyInstaller packaging\\wristguard_onedir.spec --noconfirm
"""

import os
import sys

from PyInstaller.utils.hooks import collect_all, collect_submodules

ROOT = os.path.abspath(os.path.join(SPECPATH, '..'))          # noqa: F821
PKG = os.path.join(ROOT, 'packaging')

datas = [
    # 手部关键点模型：随包内置，运行时由 smart_wrist_monitor.RES_DIR 定位
    (os.path.join(ROOT, 'hand_landmarker.task'), '.'),
]
binaries = []
hiddenimports = [
    'smart_wrist_monitor',
    'auth_db',
    'data_db',
    'lan_service',
    'remote_sync',
    'apikey_store',
    'wrist_motion',
    'bluetooth_source',
]

# ---- MediaPipe：自带 tflite/binarypb 模型与原生库，必须整体收集 ----
mp_datas, mp_binaries, mp_hidden = collect_all('mediapipe')
datas += mp_datas
binaries += mp_binaries
hiddenimports += mp_hidden

# ---- Bleak / WinRT：Windows 上真实 BLE 连接依赖这些拆分包 ----
hiddenimports += collect_submodules('winrt')
try:
    winrt_datas, winrt_binaries, _ = collect_all('winrt')
    datas += winrt_datas
    binaries += winrt_binaries
except Exception:
    pass

# ---- 可选依赖：装了就用，没装也不影响主流程 ----
for optional in ('plyer', 'sounddevice'):
    try:
        o_datas, o_binaries, o_hidden = collect_all(optional)
        datas += o_datas
        binaries += o_binaries
        hiddenimports += o_hidden
    except Exception:
        pass

# 明显的无关重量级包，排除以减小体积
excludes = [
    'tkinter', '_tkinter', 'turtle',
    'PyQt5', 'PyQt6', 'PySide2', 'PySide6',
    'IPython', 'jupyter', 'notebook', 'nbconvert', 'nbformat',
    'pytest', 'pandas', 'matplotlib.tests',
    'setuptools', 'pip', 'wheel',
]

a = Analysis(                                                  # noqa: F821
    [os.path.join(ROOT, 'wristguard_client.py')],
    pathex=[ROOT],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=excludes,
    noarchive=False,
    optimize=0,
)
pyz = PYZ(a.pure)                                              # noqa: F821

exe = EXE(                                                     # noqa: F821
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name='WristGuard',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=True,                 # 保留控制台：与原 bat 一致，关窗即停服务
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon=os.path.join(PKG, 'wristguard.ico'),
    version=os.path.join(PKG, 'version_info.txt'),
)

coll = COLLECT(                                                # noqa: F821
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    upx_exclude=[],
    name='WristGuard',
)
