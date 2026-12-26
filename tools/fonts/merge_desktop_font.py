# -*- coding: utf-8 -*-
"""桌面壳中文字体合成（phone-c 2026-12-19）。

问题：手机端中文是 975 圆体（拉丁/数字走 Google Sans Flex，靠 Android 的
`Typeface.CustomFallbackBuilder` 自定义回退链）；桌面 Compose 没有「自定义回退链」的公开 API，
只给一个 FontFamily —— 于是桌面中文只能落系统雅黑，与手机的圆体不一致。

做法：离线把两件事合成**一份**静态 TTF（每档一个文件）：
  1. 把 Google Sans Flex 可变字体实例化到目标档（正文 400：wght=400/opsz=16/ROND=0；
     标题 700：wght=700/opsz=28/ROND=100）；
  2. 以 975 圆体（upem 1000）为基底，把 GS Flex（upem 2000，缩 0.5）中所有码位的字形
     替换/补进 975（拉丁、数字、标点、符号）；中文（6763 字）仍来自 975。
结果：拉丁/数字/符号 = Google Sans Flex（与手机逐字同形），中文 = 975 圆体（与手机同族）。

用法：python -X utf8 tools/fonts/merge_desktop_font.py
产出：desktop-app/fonts/planability-sans-{400,700}.ttf
"""
import os
import sys

from fontTools.pens.recordingPen import DecomposingRecordingPen
from fontTools.pens.transformPen import TransformPen
from fontTools.pens.ttGlyphPen import TTGlyphPen
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
RES = os.path.join(ROOT, "app", "src", "main", "res", "font")
GS = os.path.join(RES, "googlesansflex.ttf")
CJK = {400: os.path.join(RES, "yuan975_400.ttf"), 700: os.path.join(RES, "yuan975_700.ttf")}
OUT_DIR = os.path.join(ROOT, "desktop-app", "fonts")

# 档位 → (wght, opsz, ROND)；与手机 Type.kt 的两族一致：正文 ROND0/opsz16，标题 ROND100/opsz28
STYLES = {
    400: (400, 16, 0),
    700: (700, 28, 100),
}


def instantiate(weight, out_path):
    f = TTFont(GS)
    instancer.instantiateVariableFont(f, {
        "wght": float(weight), "opsz": float(STYLES[weight][1]), "ROND": float(STYLES[weight][2]),
    }, inplace=True)
    f.save(out_path)


def merge(weight, latin_path, out_path):
    lat = TTFont(latin_path)
    cjk = TTFont(CJK[weight])
    upem_l, upem_c = lat["head"].unitsPerEm, cjk["head"].unitsPerEm
    scale = upem_c / upem_l
    lat_glyf, cjk_glyf = lat["glyf"], cjk["glyf"]
    lat_gs = lat.getGlyphSet()
    lcmap, ccmap = lat.getBestCmap(), cjk.getBestCmap()
    lhmtx = lat["hmtx"].metrics
    chmtx = cjk["hmtx"].metrics
    order = cjk.getGlyphOrder()
    replaced = added = 0

    # 1) 目标码位已有字形 → **原位替换**（保留原字形名/索引，不动 cmap）；没有才追加新字形名
    for cp in sorted(lcmap.keys()):
        src = lcmap[cp]
        target = ccmap.get(cp)
        if target:
            # 原位：把 975 的拉丁/数字/标点轮廓换成 GS Flex 的（缩小 scale 倍）
            rec = DecomposingRecordingPen(lat_gs, skipMissingComponents=True)
            lat_gs[src].draw(rec)
            pen = TTGlyphPen(None)
            rec.replay(TransformPen(pen, (scale, 0, 0, scale, 0, 0)))
            g = pen.glyph()
            g.compile(cjk_glyf)
            # 不能整体换对象：glyf 的 __setitem__ 会再登记一次 glyphOrder → 双计。
            # 直接改 glyf.glyphs[target]（同索引原位替换，字形名/顺序/cmap 全不动）。
            cjk_glyf.glyphs[target] = g
            adv, lsb = lhmtx[src]
            chmtx[target] = (round(adv * scale), round(lsb * scale))
            replaced += 1
        else:
            tag = "gs%04X" % cp
            rec = DecomposingRecordingPen(lat_gs, skipMissingComponents=True)
            lat_gs[src].draw(rec)
            pen = TTGlyphPen(None)
            rec.replay(TransformPen(pen, (scale, 0, 0, scale, 0, 0)))
            g = pen.glyph()
            g.compile(cjk_glyf)
            # glyf 的 __setitem__ 自己把新字形名追加进 glyphOrder（与 font.getGlyphOrder() 同一个 list）
            cjk_glyf[tag] = g
            adv, lsb = lhmtx[src]
            chmtx[tag] = (round(adv * scale), round(lsb * scale))
            for table in cjk["cmap"].tables:
                if table.isUnicode():
                    table.cmap[cp] = tag
            added += 1

    # 2) 改名（别顶着 975 的名字分发）
    name = cjk["name"]
    for rec in list(name.names):
        if rec.nameID in (1, 4, 6, 16):
            name.setName("Planability Sans" if rec.nameID != 6 else "PlanabilitySans", rec.nameID, rec.platformID, rec.platEncID, rec.langID)
    cjk["OS/2"].usWeightClass = weight
    cjk.save(out_path)
    print("merged w=%d upem %d→%d scale=%.2f replaced=%d added=%d glyphs=%d -> %s (%.1f KB)" % (
        weight, upem_l, upem_c, scale, replaced, added, len(order), out_path, os.path.getsize(out_path) / 1024))


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    tmp = os.path.join(OUT_DIR, "_tmp")
    os.makedirs(tmp, exist_ok=True)
    for w in STYLES:
        inst_path = os.path.join(tmp, "gs-%d.ttf" % w)
        instantiate(w, inst_path)
        merge(w, inst_path, os.path.join(OUT_DIR, "planability-sans-%d.ttf" % w))
    for f in os.listdir(tmp):
        os.remove(os.path.join(tmp, f))
    os.rmdir(tmp)


if __name__ == "__main__":
    sys.exit(main())
