#!/usr/bin/env python3
"""
Собирает из Hack (https://github.com/source-foundry/Hack, v3.003, MIT) шрифт «AvianFire Mono» для редакторов кода.

Зачем: в Java на macOS шрифт из файла (в отличие от системного Menlo) получает ширину знака 9 px вместо 8 при размере 14, у жирного
начертания она другая, и колонки кода «плывут». Здесь:
- у всех знаков шаг сокращён с 1233 до 1170 единиц (из 2048), контуры сдвинуты к центру ячейки;
- контуры утолщены на WEIGHT единиц (расширение контура на WEIGHT/2 с каждой стороны), потому что Menlo с macOS выглядит плотнее
  Hack (системные шрифты macOS рисует CoreText с утолщением, шрифт из файла нет);
- у широких букв (м, щ, ж, w, W, Ж, Д и др.) после этого не остаётся зазора до соседей: их контур сжимается по горизонтали ровно
  настолько, чтобы зазор был не меньше MIN_GAP, а у букв, которые и в Hack были почти вплотную, не меньше, чем в Hack минус сокращение шага;
- подсказки хинтинга убраны (после правки контуров они неверны), составные знаки разложены на контуры;
- семейство переименовано.

Запуск: pip install fonttools skia-pathops (исходные Hack-*.ttf из релиза v3.003)
        python3 tools/make-hack-tight.py <папка с Hack-*.ttf> src/main/resources/fonts/avianfire-mono [утолщение] [семейство] [утолщение точки нуля]
"""
import glob
import os
import sys

import pathops
from fontTools.pens.cu2quPen import Cu2QuPen
from fontTools.pens.recordingPen import DecomposingRecordingPen
from fontTools.pens.transformPen import TransformPen
from fontTools.pens.ttGlyphPen import TTGlyphPen
from fontTools.ttLib import TTFont
from fontTools.ttLib.tables import ttProgram

OLD, NEW = 1233, 1170
WEIGHT = 36
# Утолщение точки внутри нуля. Точка тонкая, и то же утолщение, что у остальных контуров, делает её массивной и съедает просвет
# до кольца, поэтому утолщается она меньше (0: как в Hack, 36: как у остальных).
DOT_WEIGHT = 12
# Масштаб точки по ширине и высоте вокруг её центра (1.0: без изменения).
DOT_SCALE_X = 0.5
DOT_SCALE_Y = 0.7
ZERO = "uni0030"
MIN_GAP = 60
FAMILY = "AvianFire Mono"
PS = "AvianFireMono"


def embolden(path, weight: int):
    if weight <= 0:
        return path
    band = pathops.Path(path)
    band.stroke(weight, pathops.LineCap.BUTT_CAP, pathops.LineJoin.MITER_JOIN, 4)
    band.convertConicsToQuads()
    return pathops.op(path, band, pathops.PathOp.UNION, fix_winding=True)


def rebuilt(glyph_set, name: str, dx: int, advance: int, gap: int):
    """
    Контуры знака (составные разложены), сдвинутые на [dx] и утолщённые на WEIGHT. [advance] это новый шаг знака, [gap] зазор до
    соседей, который у знака был в Hack (при его шаге); если после правок зазора меньше нужного, знак сжимается по горизонтали.
    """
    recording = DecomposingRecordingPen(glyph_set)
    glyph_set[name].draw(recording)
    path = pathops.Path()
    recording.replay(TransformPen(path.getPen(), (1, 0, 0, 1, dx, 0)))
    contours = list(path.contours)
    if name == ZERO and len(contours) == 3:
        # точка это самый маленький контур
        def area(c):
            x0, y0, x1, y1 = pathops.Path(c).bounds
            return (x1 - x0) * (y1 - y0)
        dot = min(contours, key=area)
        rest = pathops.Path()
        for c in contours:
            if c is not dot:
                rest.addPath(pathops.Path(c))
        dot_path = embolden(pathops.Path(dot), DOT_WEIGHT)
        x0, y0, x1, y1 = dot_path.bounds
        cx, cy = (x0 + x1) / 2, (y0 + y1) / 2
        scaled = pathops.Path()
        dot_path.draw(TransformPen(scaled.getPen(), (DOT_SCALE_X, 0, 0, DOT_SCALE_Y, cx * (1 - DOT_SCALE_X), cy * (1 - DOT_SCALE_Y))))
        path = pathops.op(embolden(rest, WEIGHT), scaled, pathops.PathOp.UNION, fix_winding=True)
    else:
        path = embolden(path, WEIGHT)
    if advance > 0:
        x_min, _, x_max, _ = path.bounds
        width = x_max - x_min
        need = min(MIN_GAP, gap - (OLD - NEW))
        if advance - width < need and width > 0:
            k = (advance - need) / width
            centre = (x_min + x_max) / 2
            squeezed = pathops.Path()
            path.draw(TransformPen(squeezed.getPen(), (k, 0, 0, 1, centre * (1 - k), 0)))
            path = squeezed
    pen = TTGlyphPen(None)
    path.draw(Cu2QuPen(pen, 1.0, reverse_direction=True))
    return pen.glyph()


def convert(src: str, dst: str) -> None:
    style = os.path.basename(src)[len("Hack-"):-len(".ttf")]
    font = TTFont(src)
    for table in ("hdmx", "fpgm", "prep", "cvt ", "VDMX", "LTSH", "gasp", "DSIG", "TTFA"):
        if table in font:
            del font[table]
    glyf, hmtx = font["glyf"], font["hmtx"]
    glyph_set = font.getGlyphSet()
    names = font.getGlyphOrder()
    new_glyphs = {}
    for g in names:
        glyph = glyf[g]
        if glyph.numberOfContours == 0:
            continue
        # знаки без ширины (комбинируемые) остаются на месте: сдвигается только основа
        advance = hmtx[g][0]
        glyph.recalcBounds(glyf)
        gap = advance - (glyph.xMax - glyph.xMin)
        new_glyphs[g] = rebuilt(glyph_set, g, 0 if advance == 0 else -round((OLD - NEW) / 2), NEW if advance == OLD else 0, gap)
    for g, glyph in new_glyphs.items():
        glyph.program = ttProgram.Program()
        glyph.program.fromBytecode(b"")
        glyf[g] = glyph
    for g in names:
        glyph = glyf[g]
        glyph.recalcBounds(glyf)
        advance = hmtx[g][0]
        hmtx[g] = (NEW if advance == OLD else advance, glyph.xMin if glyph.numberOfContours else 0)
    font["hhea"].advanceWidthMax = NEW
    maxp = font["maxp"]
    maxp.maxSizeOfInstructions = maxp.maxFunctionDefs = maxp.maxStorage = maxp.maxTwilightPoints = 0
    for rec in font["name"].names:
        if rec.nameID in (1, 16):
            rec.string = FAMILY
        elif rec.nameID == 4:
            rec.string = f"{FAMILY} {style}"
        elif rec.nameID in (3, 6):
            rec.string = f"{PS}-{style}"
    font.save(dst)


if __name__ == "__main__":
    source, target = sys.argv[1], sys.argv[2]
    WEIGHT = int(sys.argv[3]) if len(sys.argv) > 3 else WEIGHT
    if len(sys.argv) > 5:
        DOT_WEIGHT = int(sys.argv[5])
    if len(sys.argv) > 7:
        DOT_SCALE_X, DOT_SCALE_Y = float(sys.argv[6]), float(sys.argv[7])
    if len(sys.argv) > 4:
        FAMILY = sys.argv[4]
        PS = FAMILY.replace(" ", "")
    for path in sorted(glob.glob(os.path.join(source, "Hack-*.ttf"))):
        style = os.path.basename(path)[len("Hack-"):-len(".ttf")]
        convert(path, os.path.join(target, f"{PS}-{style}.ttf"))
        print("ok", style)
