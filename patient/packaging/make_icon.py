# -*- coding: utf-8 -*-
"""生成 WristGuard 程序图标（抗锯齿：4x 超采样后缩小）。"""
import os
from PIL import Image, ImageDraw

S = 1024
TOP = (30, 111, 191)     # #1e6fbf
BOT = (15, 157, 138)     # #0f9d8a
WHITE = (255, 255, 255, 255)


def bg(size, radius_ratio=0.225):
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    grad = Image.new("RGBA", (size, size))
    gd = ImageDraw.Draw(grad)
    for y in range(size):
        t = y / (size - 1)
        gd.line([(0, y), (size, y)], fill=(
            int(TOP[0] + (BOT[0] - TOP[0]) * t),
            int(TOP[1] + (BOT[1] - TOP[1]) * t),
            int(TOP[2] + (BOT[2] - TOP[2]) * t), 255))
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, size - 1, size - 1],
                                           radius=int(size * radius_ratio), fill=255)
    img.paste(grad, (0, 0), mask)
    return img


def make(out):
    img = bg(S)
    cx = cy = S // 2

    # 手环：倾斜椭圆环（半透明白打底）
    R = int(S * 0.335)
    ring = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(ring).ellipse(
        [cx - R, cy - int(R * 0.60), cx + R, cy + int(R * 0.60)],
        outline=(255, 255, 255, 80), width=int(S * 0.045))
    img.alpha_composite(ring.rotate(-20, resample=Image.BICUBIC, center=(cx, cy)))

    # 脉搏折线（实白，压在环上）
    d = ImageDraw.Draw(img)
    pts = [(cx - 300, cy + 30), (cx - 175, cy + 30), (cx - 110, cy - 105),
           (cx - 20, cy + 130), (cx + 60, cy + 30), (cx + 185, cy + 30),
           (cx + 245, cy - 45), (cx + 305, cy + 30)]
    d.line(pts, fill=WHITE, width=int(S * 0.062), joint="curve")

    img.save(out, sizes=[(256, 256), (128, 128), (64, 64), (48, 48), (32, 32), (16, 16)])
    img.resize((256, 256), Image.LANCZOS).save(out.replace(".ico", "_preview.png"))
    print("saved", out)


make(os.path.join(os.path.dirname(os.path.abspath(__file__)), "wristguard.ico"))
