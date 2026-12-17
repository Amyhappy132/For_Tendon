# -*- mode: python ; coding: utf-8 -*-
"""
WristGuard 打包配置（单文件便携版）

产物：dist-single/WristGuard.exe —— 单个 exe 文件，双击即用，便于拷贝分发。
代价：每次启动需把内置运行时解压到临时目录，首次启动约 5~15 秒（视磁盘而定），
      且体积与目录版相当（都是 ~200MB 级的自解压包）。

构建命令（在项目根目录）：
    .venv\\Scripts\\python.exe -m PyInstaller packaging\\wristguard_onefile.spec --noconfirm
"""

import os

from PyInstaller.utils.hooks import collect_all, collect_submodules

ROOT = os.path.abspath(os.path.join(SPECPATH, '..'))          # noqa: F821
PKG = os.path.join(ROOT, 'packaging')

datas = [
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

mp_datas, mp_binaries, mp_hidden = collect_all('mediapipe')
datas += mp_datas
binaries += mp_binaries
hiddenimports += mp_hidden

hiddenimports += collect_submodules('winrt')
try:
    winrt_datas, winrt_binaries, _ = collect_all('winrt')
    datas += winrt_datas
    binaries += winrt_binaries
except Exception:
    pass

for optional in ('plyer', 'sounddevice'):
    try:
        o_datas, o_binaries, o_hidden = collect_all(optional)
        datas += o_datas
        binaries += o_binaries
        hiddenimports += o_hidden
    except Exception:
        pass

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
    a.binaries,
    a.datas,
    [],
    name='WristGuard',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    upx_exclude=[],
    runtime_tmpdir=None,
    console=True,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon=os.path.join(PKG, 'wristguard.ico'),
    version=os.path.join(PKG, 'version_info.txt'),
)
