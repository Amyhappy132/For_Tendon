"""生成两个桌面程序的图标（.ico，含多尺寸）。"""
import math
from PIL import Image, ImageDraw

S = 1024
BLUE_TOP = (59, 130, 246)
BLUE_BOT = (30, 64, 175)
WHITE = (255, 255, 255, 255)


def gradient_bg(size, radius_ratio=0.225):
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    r = int(size * radius_ratio)
    grad = Image.new("RGBA", (size, size))
    gd = ImageDraw.Draw(grad)
    for y in range(size):
        t = y / (size - 1)
        gd.line([(0, y), (size, y)], fill=(
            int(BLUE_TOP[0] + (BLUE_BOT[0] - BLUE_TOP[0]) * t),
            int(BLUE_TOP[1] + (BLUE_BOT[1] - BLUE_TOP[1]) * t),
            int(BLUE_TOP[2] + (BLUE_BOT[2] - BLUE_TOP[2]) * t), 255))
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, size - 1, size - 1], radius=r, fill=255)
    img.paste(grad, (0, 0), mask)
    return img


def make(kind, out):
    img = gradient_bg(S)
    cx = cy = S // 2

    # 护腕环：略微倾斜的椭圆环，居中
    R = int(S * 0.335)
    ring = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(ring).ellipse(
        [cx - R, cy - int(R * 0.60), cx + R, cy + int(R * 0.60)],
        outline=(255, 255, 255, 85), width=int(S * 0.045))
    ring = ring.rotate(-20, resample=Image.BICUBIC, center=(cx, cy))
    img.alpha_composite(ring)

    d = ImageDraw.Draw(img)
    if kind == "doctor":
        # 脉搏折线（居中、压在环上）
        pts = [(cx - 300, cy + 30), (cx - 175, cy + 30), (cx - 110, cy - 105),
               (cx - 20, cy + 130), (cx + 60, cy + 30), (cx + 185, cy + 30),
               (cx + 245, cy - 45), (cx + 305, cy + 30)]
        d.line(pts, fill=WHITE, width=int(S * 0.062), joint="curve")
    else:
        # 柱状图
        base = cy + 150
        for i, h in enumerate([110, 210, 310, 410]):
            x = cx - 285 + i * 190
            d.rounded_rectangle([x - 55, base - h, x + 55, base], radius=28, fill=WHITE)

    img.save(out, sizes=[(256, 256), (128, 128), (64, 64), (48, 48), (32, 32), (16, 16)])
    img.resize((256, 256), Image.LANCZOS).save(out.replace(".ico", ".png"))
    print("saved", out)


make("doctor", "C:/Users/sasuke/WorkBuddy/1/apk2exe/assets/icon-doctor.ico")
make("admin", "C:/Users/sasuke/WorkBuddy/1/apk2exe/assets/icon-admin.ico")
