"""Generate the fixed PoC repertoire from Utatane using Pillow, numpy and msdf-atlas-gen 1.4."""
import argparse
import hashlib
import json
import subprocess
import tempfile
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

SIZE = 40
TILE = 56
BASE = (6, 39)
COLUMNS = 16
REPERTOIRE = ''.join(chr(n) for n in range(32, 127)) + '日本語入力構築監視障害機器識別温度電池・。'
SOURCE = '86e045865882b2db10557310db904a97d7a2ca3fdf90e23cf83e0c22b1ee7121'


def erode(mask, radius):
    padded = np.pad(mask, radius)
    return np.minimum.reduce([
        padded[radius+y:radius+y+TILE, radius+x:radius+x+TILE]
        for y in range(-radius, radius+1) for x in range(-radius, radius+1)
        if x*x + y*y <= radius*radius
    ])


def generate(font_path, exe, dest, work):
    if hashlib.sha256(font_path.read_bytes()).hexdigest() != SOURCE:
        raise ValueError('expected Utatane Regular v1.2.1')
    charset = work / 'charset'
    charset.write_text(' '.join(str(ord(c)) for c in REPERTOIRE))
    raw, metadata = work / 'mtsdf.png', work / 'atlas.json'
    subprocess.run([exe, '-font', font_path, '-charset', charset, '-type', 'mtsdf', '-size', str(SIZE),
                    '-pxrange', '8', '-pxalign', 'on', '-yorigin', 'top', '-imageout', raw,
                    '-json', metadata, '-threads', '1'], check=True)
    packed = Image.open(raw).convert('RGBA')
    entries = {g['unicode']: g for g in json.loads(metadata.read_text())['glyphs']}
    font = ImageFont.truetype(str(font_path), SIZE)
    dims = (TILE*COLUMNS, TILE*((len(REPERTOIRE)+COLUMNS-1)//COLUMNS))
    # Stroke the source outlines before rasterization. Compile only the offline reference tool.
    ft_flags = subprocess.check_output(['pkg-config', '--cflags', '--libs', 'freetype2'], text=True).split()
    helper = work/'stroker'
    subprocess.run(['cc', '-O2', Path(__file__).with_name('stroker.c'), '-o', helper, *ft_flags], check=True)
    data = subprocess.check_output([helper, font_path], input=charset.read_bytes())
    strokes = np.frombuffer(data, dtype='uint8').reshape(len(REPERTOIRE), 2, TILE, TILE)
    masks, fields, borders = (Image.new('RGBA', dims) for _ in range(3))
    for index, char in enumerate(REPERTOIRE):
        origin = (index % COLUMNS*TILE, index//COLUMNS*TILE)
        entry = entries[ord(char)]
        if char == ' ':
            continue
        ab, pb = entry['atlasBounds'], entry['planeBounds']
        # Atlas bounds are texel centers. Both coordinate systems use a top-left origin.
        crop = packed.crop((int(ab['left']), int(ab['top']), int(ab['right'])+1, int(ab['bottom'])+1))
        tile = Image.new('RGBA', (TILE, TILE))
        offset = (BASE[0] + round(pb['left']*SIZE-.5), BASE[1] + round(pb['top']*SIZE-.5))
        tile.paste(crop, offset)
        fields.paste(tile, origin)
        mask = Image.new('L', (TILE,TILE))
        ImageDraw.Draw(mask).text(BASE, char, fill=255, font=font, anchor='ls', stroke_width=0)
        a = np.asarray(mask)
        f1, f2 = erode(a, 1), erode(a, 2)
        # Find the center of narrow strokes in the final silhouette, including at joins.
        distance = np.asarray(tile)[:, :, 3].astype(float)
        ridge = np.zeros_like(distance)
        for dx, dy in [(1,0), (0,1), (1,1), (1,-1)]:
            before = np.roll(distance, (dy,dx), axis=(0,1))
            after = np.roll(distance, (-dy,-dx), axis=(0,1))
            ridge = np.maximum(ridge, np.maximum(0, distance - np.maximum(before, after)))
        protect = (255*np.clip(ridge/10, 0, 1)*np.clip((distance-116)/22, 0, 1)).astype('uint8')
        borders.paste(Image.fromarray(np.stack([a, np.minimum(a, strokes[index,0]),
                                               np.minimum(a, strokes[index,1]), protect], axis=-1)), origin)
        masks.paste(Image.fromarray(np.stack([a, f1, f2, protect], axis=-1)), origin)
    for name, img in [('coverage', masks), ('mtsdf', fields), ('border', borders)]:
        img.save(dest / (name+'.png'))
    (dest/'repertoire.txt').write_text(REPERTOIRE, encoding='utf-8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('font', type=Path)
    parser.add_argument('msdf_atlas_gen')
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    args.output.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory() as tmp:
        generate(args.font, args.msdf_atlas_gen, args.output, Path(tmp))
