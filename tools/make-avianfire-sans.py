#!/usr/bin/env python3
"""
Делает из Roboto (https://github.com/googlefonts/roboto, файлы из flatlaf-fonts-roboto 2.137, Apache-2.0) шрифт «AvianFire Sans» для
интерфейса: меняются только имена семейства в таблице name, контуры, хинтинг и метрики остаются как у Roboto.
Авторские права и ссылка на лицензию в таблице name сохранены, текст лицензии лежит рядом со шрифтами (LICENSE.txt).

В Roboto нет символов клавиш macOS, а Java не подставляет их из системных шрифтов в обычном тексте (вместо них квадратики), поэтому в шрифт
добавлены ⌘ ⌥ ⇧ ⌃ ← ↑ → ↓ ↖ ↘ ⌫ ⌦ ⇥ ⎋ ⇪ (Noto Sans Symbols 2 и Noto Sans Symbols, OFL 1.1) и ↵ ▴ ▸ ▾ ◂ ▲ ▶ ▼ ◀ ● ↳ (Hack, MIT; ▲ ▶ ▼ ◀ ● ✓ ☑ ✕ из Noto Sans Symbols 2), ⋮ рисуется кодом (три квадрата); во всех начертаниях взяты контуры Regular.
Контуры Noto масштабируются с 1000 до 2048 единиц на em (высота ⌘ получается около высоты заглавных Roboto).

Запуск: pip install fonttools
        python3 tools/make-avianfire-sans.py <папка с Roboto-*.ttf> src/main/resources/fonts/avianfire-sans <папка с символами>
Берутся Regular, Italic, Bold и BoldItalic. В папке с символами: NotoSansSymbols2-Regular.ttf, NotoSansSymbols-Regular.ttf, Hack-Regular.ttf.
"""
import os
import sys

from fontTools.pens.transformPen import TransformPen
from fontTools.pens.ttGlyphPen import TTGlyphPen
from fontTools.ttLib import TTFont

FAMILY = "AvianFire Sans"
PS = "AvianFireSans"
STYLES = ("Regular", "Italic", "Bold", "BoldItalic")


# Знаки и источники в порядке предпочтения (берётся первый шрифт, где знак есть).
SYMBOL_CHARS = "\u2318\u2325\u21e7\u2303\u21b5\u2190\u2191\u2192\u2193\u2196\u2198\u232b\u2326\u21e5\u238b\u21ea\u25b4\u25b8\u25be\u25c2\u25b2\u25b6\u25bc\u25c0\u25cf\u21b3\u2713\u2611\u2715"
DONORS = ("NotoSansSymbols2-Regular.ttf", "NotoSansSymbols-Regular.ttf", "Hack-Regular.ttf")


def add_symbols(font: TTFont, symbols_dir: str) -> None:
    donors = [TTFont(os.path.join(symbols_dir, f)) for f in DONORS]
    em = font["head"].unitsPerEm
    for char in SYMBOL_CHARS:
        donor = next(d for d in donors if ord(char) in d.getBestCmap())
        scale = em / donor["head"].unitsPerEm
        donor_name = donor.getBestCmap()[ord(char)]
        pen = TTGlyphPen(None)
        donor.getGlyphSet()[donor_name].draw(TransformPen(pen, (scale, 0, 0, scale, 0, 0)))
        name = f"uni{ord(char):04X}"
        glyph = pen.glyph()
        glyph.recalcBounds(font["glyf"])
        font["glyf"][name] = glyph
        font["hmtx"][name] = (round(donor["hmtx"][donor_name][0] * scale), glyph.xMin)
        for table in font["cmap"].tables:
            if table.isUnicode():
                table.cmap[ord(char)] = name
    font.setGlyphOrder(font["glyf"].glyphOrder)


def add_vertical_ellipsis(font: TTFont) -> None:
    """⋮ (U+22EE): три квадрата одну над другой, в шрифтах-донорах знака нет."""
    em = font["head"].unitsPerEm
    side, gap, left = round(em * 0.11), round(em * 0.13), round(em * 0.10)
    base = round(em * 0.05)
    pen = TTGlyphPen(None)
    for i in range(3):
        y = base + i * (side + gap) + round(em * 0.12)
        pen.moveTo((left, y)); pen.lineTo((left, y + side)); pen.lineTo((left + side, y + side)); pen.lineTo((left + side, y)); pen.closePath()
    name = "uni22EE"
    glyph = pen.glyph()
    glyph.recalcBounds(font["glyf"])
    font["glyf"][name] = glyph
    font["hmtx"][name] = (left * 2 + side, left)
    for table in font["cmap"].tables:
        if table.isUnicode():
            table.cmap[0x22EE] = name
    font.setGlyphOrder(font["glyf"].glyphOrder)


def rename(src: str, dst: str, style: str, symbols_dir: str) -> None:
    font = TTFont(src)
    add_symbols(font, symbols_dir)
    add_vertical_ellipsis(font)
    for rec in font["name"].names:
        if rec.nameID in (1, 16):
            rec.string = FAMILY
        elif rec.nameID == 4:
            rec.string = f"{FAMILY} {style}" if style != "Regular" else FAMILY
        elif rec.nameID in (3, 6):
            rec.string = f"{PS}-{style}"
    font.save(dst)


if __name__ == "__main__":
    source, target, symbols = sys.argv[1], sys.argv[2], sys.argv[3]
    os.makedirs(target, exist_ok=True)
    for style in STYLES:
        rename(os.path.join(source, f"Roboto-{style}.ttf"), os.path.join(target, f"{PS}-{style}.ttf"), style, symbols)
        print("ok", style)
