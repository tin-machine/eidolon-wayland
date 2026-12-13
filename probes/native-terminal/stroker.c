/* Offline reference for the inner border of individual fixture glyphs.
 * Input on stdin is a list of decimal Unicode scalars.
 * Output per glyph is two 56x56 coverage planes, for radii 1 and 2. */
#include <ft2build.h>
#include FT_FREETYPE_H
#include FT_GLYPH_H
#include FT_STROKER_H
#include <stdio.h>
#include <stdlib.h>

static int plane(FT_Face face, FT_Stroker stroker, unsigned long code, int radius) {
    unsigned char tile[56][56] = {{0}};
    FT_Glyph glyph = NULL;
    if (FT_Load_Char(face, code, FT_LOAD_NO_BITMAP) ||
        FT_Get_Glyph(face->glyph, &glyph)) return 1;
    FT_Stroker_Set(stroker, radius*64, FT_STROKER_LINECAP_ROUND, FT_STROKER_LINEJOIN_ROUND, 0);
    int error = FT_Glyph_StrokeBorder(&glyph, stroker, 1, 1);
    if (!error) error = FT_Glyph_To_Bitmap(&glyph, FT_RENDER_MODE_NORMAL, NULL, 1);
    if (!error) {
        FT_BitmapGlyph bg = (FT_BitmapGlyph)glyph;
        FT_Bitmap *bm = &bg->bitmap;
        for (unsigned int y=0; y<bm->rows; ++y) {
            for (unsigned int x=0; x<bm->width; ++x) {
                int tx = 6 + bg->left + (int)x, ty = 39 - bg->top + (int)y;
                if (tx>=0 && tx<56 && ty>=0 && ty<56) tile[ty][tx] = bm->buffer[y*bm->pitch+x];
            }
        }
        error = fwrite(tile, 1, sizeof tile, stdout) != sizeof tile;
    }
    FT_Done_Glyph(glyph);
    return error;
}

int main(int argc, char **argv) {
    FT_Library library;
    FT_Face face;
    FT_Stroker stroker;
    if (argc!=2 || FT_Init_FreeType(&library) || FT_New_Face(library, argv[1], 0, &face) ||
        FT_Set_Pixel_Sizes(face, 0, 40) || FT_Stroker_New(library, &stroker)) return 1;
    unsigned long code;
    while (scanf("%lu", &code)==1)
        if (plane(face, stroker, code, 1) || plane(face, stroker, code, 2)) return 1;
    FT_Stroker_Done(stroker); FT_Done_Face(face); FT_Done_FreeType(library);
    return ferror(stdin) || fflush(stdout)==EOF;
}
