#!/usr/bin/env python3
"""Telegram release notice for Windows/Mac: banner photo + caption + buttons.

Highlights come from a fixed `## 通告亮点` section in the release notes
(max 3 bullet lines). No section -> title + buttons only, nothing invented.
sendPhoto failure falls back to a plain-text sendMessage so the notice
is never lost.
"""
import html
import json
import os
import re
import sys
import urllib.request
import uuid

from PIL import Image, ImageDraw, ImageFilter, ImageFont

BLUE = (21, 92, 255)  # #155CFF brand
BLUE_D = (10, 58, 180)
SKY = (140, 195, 255)
INK = (18, 28, 48)
GREY = (110, 122, 145)
WHITE = (255, 255, 255)

FONT_CANDIDATES = [
    "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
    "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc",
]
FONT_BOLD_CANDIDATES = [
    "/usr/share/fonts/opentype/noto/NotoSansCJK-Bold.ttc",
    "/usr/share/fonts/truetype/noto/NotoSansCJK-Bold.ttc",
]


def font_path(bold=False):
    for p in FONT_BOLD_CANDIDATES if bold else FONT_CANDIDATES:
        if os.path.exists(p):
            return p
    for p in FONT_CANDIDATES:
        if os.path.exists(p):
            return p
    raise FileNotFoundError("Noto Sans CJK font not found")


def font(size, bold=False):
    return ImageFont.truetype(font_path(bold), size)


def parse_highlights(body):
    """Bullets under a `## 通告亮点` heading, at most 3."""
    if not body:
        return []
    lines = body.splitlines()
    out = []
    in_section = False
    for line in lines:
        stripped = line.strip()
        if re.match(r"^#{1,6}\s", stripped):
            in_section = "通告亮点" in stripped
            continue
        if in_section:
            m = re.match(r"^[-*•]\s+(.*\S)\s*$", stripped)
            if m:
                out.append(m.group(1))
                if len(out) == 3:
                    break
    return out


def banner(version, tagline, logo_path, w=1200, h=630):
    img = Image.new("RGB", (w, h))
    d = ImageDraw.Draw(img)
    for y in range(h):
        t = y / max(h - 1, 1)
        d.line([(0, y), (w, y)],
               fill=tuple(int(BLUE[i] + (BLUE_D[i] - BLUE[i]) * t) for i in range(3)))
    glow = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    gd.ellipse([w - 420, -260, w + 180, 340], fill=SKY + (90,))
    gd.ellipse([-220, h - 300, 320, h + 240], fill=SKY + (60,))
    img = Image.alpha_composite(img.convert("RGBA"), glow.filter(ImageFilter.GaussianBlur(90)))

    d = ImageDraw.Draw(img, "RGBA")
    d.rounded_rectangle([56, 56, w - 56, h - 56], 36, fill=(255, 255, 255, 235))
    d.rounded_rectangle([56, 56, w - 56, h - 56], 36, outline=(255, 255, 255, 255), width=2)

    logo = Image.open(logo_path).convert("RGBA")
    logo = logo.crop(logo.getchannel("A").getbbox())
    lw = int(logo.width * 150 / logo.height)
    logo = logo.resize((lw, 150), Image.LANCZOS)
    img.alpha_composite(logo, (120, 120))

    d = ImageDraw.Draw(img, "RGBA")
    d.text((120 + lw + 36, 138), "FlinkVPN", font=font(76, True), fill=INK)
    d.text((120 + lw + 38, 228), "FlinkVPN", font=font(40), fill=GREY)

    pill = "Windows / Mac"
    pf = font(38, True)
    tw = d.textlength(pill, font=pf)
    d.rounded_rectangle([120, 330, 120 + tw + 56, 398], 34, fill=BLUE + (255,))
    d.text((148, 342), pill, font=pf, fill=WHITE)

    d.text((118, 416), version, font=font(84, True), fill=BLUE)
    vw = d.textlength(version, font=font(84, True))
    d.text((118 + vw + 30, 452), "新版本发布", font=font(44, True), fill=INK)
    d.text((120, 524), tagline, font=font(32), fill=GREY)
    return img.convert("RGB")


def caption(tag, highlights):
    lines = [f"<b>【FlinkVPN Windows/Mac {html.escape(tag)}】新版本已发布</b>"]
    if highlights:
        lines += ["", "<b>本次更新</b>"]
        lines += [f"• {html.escape(h)}" for h in highlights]
    lines += ["", "Windows MSI / Mac dmg·zip 双下载", "详细更新说明见发布页"]
    return "\n".join(lines)


def plain_text(tag, highlights, release_url):
    lines = [f"【FlinkVPN Windows/Mac {tag}】新版本已发布"]
    if highlights:
        lines += ["", "本次更新"]
        lines += [f"• {h}" for h in highlights]
    lines += ["", f"下载与核验：{release_url}",
              "使用问题请到官方群：https://t.me/flylinevpn"]
    return "\n".join(lines)


def keyboard(assets, release_url):
    win = next((a["browser_download_url"] for a in assets
                if a["name"].lower().endswith(".msi")), release_url)
    mac = next((a["browser_download_url"] for a in assets
                if a["name"].lower().endswith(".dmg")), release_url)
    return {"inline_keyboard": [
        [{"text": "⬇ 下载 Windows 版", "url": win}],
        [{"text": "⬇ 下载 Mac 版", "url": mac}],
        [{"text": "官方群 · 问题反馈", "url": "https://t.me/flylinevpn"}],
    ]}


def post_multipart(url, fields, file_field, filename, file_bytes):
    boundary = uuid.uuid4().hex
    body = b""
    for name, value in fields.items():
        body += (f"--{boundary}\r\nContent-Disposition: form-data; "
                 f"name=\"{name}\"\r\n\r\n{value}\r\n").encode()
    body += (f"--{boundary}\r\nContent-Disposition: form-data; "
             f"name=\"{file_field}\"; filename=\"{filename}\"\r\n"
             f"Content-Type: image/png\r\n\r\n").encode()
    body += file_bytes + f"\r\n--{boundary}--\r\n".encode()
    req = urllib.request.Request(
        url, data=body,
        headers={"Content-Type": f"multipart/form-data; boundary={boundary}"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read())


def post_json(url, payload):
    req = urllib.request.Request(
        url, data=json.dumps(payload).encode(),
        headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read())


def main():
    token = os.environ["BOT_TOKEN"]
    chat_id = os.environ["CHAT_ID"]
    tag = os.environ["TAG"]
    release_url = os.environ["RELEASE_URL"]
    body = os.environ.get("RELEASE_BODY", "")
    assets = json.loads(os.environ.get("RELEASE_ASSETS", "[]"))
    logo_path = os.environ.get("LOGO_PATH", "macos/swiftui/Resources/logo.png")

    highlights = parse_highlights(body)
    tagline = highlights[0][:36] if highlights else "Windows MSI / Mac dmg 双下载"
    cap = caption(tag, highlights)
    kb = keyboard(assets, release_url)

    if os.environ.get("TG_DRY_RUN"):
        img = banner(tag, tagline, logo_path)
        img.save("/tmp/tg-banner.png")
        print("banner /tmp/tg-banner.png", img.size)
        print(cap)
        print(json.dumps(kb, ensure_ascii=False))
        return

    api = f"https://api.telegram.org/bot{token}"
    try:
        img = banner(tag, tagline, logo_path)
        import io
        buf = io.BytesIO()
        img.save(buf, "PNG")
        result = post_multipart(
            f"{api}/sendPhoto",
            {"chat_id": chat_id, "caption": cap, "parse_mode": "HTML",
             "reply_markup": json.dumps(kb)},
            "photo", "banner.png", buf.getvalue())
        if not result.get("ok"):
            raise RuntimeError(f"sendPhoto not ok: {result}")
        print("sendPhoto ok")
    except Exception as exc:  # fall back so the notice is never lost
        print(f"sendPhoto failed ({exc}), falling back to sendMessage",
              file=sys.stderr)
        result = post_json(f"{api}/sendMessage", {
            "chat_id": chat_id,
            "text": plain_text(tag, highlights, release_url),
            "disable_web_page_preview": True,
            "reply_markup": kb,
        })
        if not result.get("ok"):
            raise RuntimeError(f"sendMessage not ok: {result}")
        print("sendMessage fallback ok")


if __name__ == "__main__":
    main()
