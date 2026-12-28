#!/usr/bin/env python3
# 生成 ADB工具箱 启动图标：白底、红字「ADB」、圆角方形。
# 自研绘制，不使用任何第三方图标资源。
import os
from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "app", "src", "main", "res")
FONT = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"  # 可替换为系统可用的粗体 TTF
RED = (214, 32, 32, 255)
WHITE = (255, 255, 255, 255)

# 密度 -> 像素（Android 启动图标常见规格）
DENS = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}

def rounded_mask(size, radius):
    m = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(m)
    d.rounded_rectangle([0, 0, size - 1, size - 1], radius=radius, fill=255)
    return m

def make_icon(size):
    scale = 4
    s = size * scale
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    # 白底圆角
    d.rounded_rectangle([0, 0, s - 1, s - 1], radius=int(s * 0.22), fill=WHITE)
    # 红字 ADB 居中
    font = ImageFont.truetype(FONT, int(s * 0.42))
    text = "ADB"
    bbox = d.textbbox((0, 0), text, font=font)
    tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
    x = (s - tw) / 2 - bbox[0]
    y = (s - th) / 2 - bbox[1]
    d.text((x, y), text, font=font, fill=RED)
    # 圆角遮罩
    mask = rounded_mask(s, int(s * 0.22))
    out = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out.resize((size, size), Image.LANCZOS)

for dens, size in DENS.items():
    icon = make_icon(size)
    for sub in (f"drawable-{dens}", f"mipmap-{dens}"):
        d = os.path.join(ROOT, sub)
        os.makedirs(d, exist_ok=True)
        icon.save(os.path.join(d, "ic_launcher.png"))
    print(f"{dens}: {size}px ok")
