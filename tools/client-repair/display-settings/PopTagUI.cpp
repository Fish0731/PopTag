#include "DisplaySettings.h"
#include <stdio.h>
#include <string.h>
#include <math.h>

namespace poptag {

namespace {

struct QuadVert {
    float x, y, z, rhw;
    DWORD color;
    float u, v;
};

struct ColorRGBA {
    uint8_t r, g, b, a;
};

inline uint32_t PackBGRA(uint8_t r, uint8_t g, uint8_t b, uint8_t a = 255) {
    return (static_cast<uint32_t>(a) << 24) |
           (static_cast<uint32_t>(r) << 16) |
           (static_cast<uint32_t>(g) << 8)  |
           static_cast<uint32_t>(b);
}

inline uint8_t LerpU8(uint8_t a, uint8_t b, float t) {
    float v = a + (b - a) * t;
    if (v < 0.0f) v = 0.0f;
    if (v > 255.0f) v = 255.0f;
    return static_cast<uint8_t>(v + 0.5f);
}

// =============================================================================
// Native PopTag CxUni.fft 12x12 Bitmap Font Loader (100% Pixel-Exact Native Font)
// =============================================================================
class NativeFftFont {
public:
    static constexpr size_t kHeaderSize   = 32;
    static constexpr size_t kGlyphCount   = 65536;
    static constexpr size_t kGlyphStride  = 19; // 1B advance width + 18B (12x12 1bpp MSB-first)
    static constexpr size_t kTableSize    = kHeaderSize + kGlyphCount * kGlyphStride;

    uint8_t* data = nullptr;
    bool attempted = false;
    bool loaded = false;

    ~NativeFftFont() {
        if (data) {
            HeapFree(GetProcessHeap(), 0, data);
            data = nullptr;
        }
    }

    bool EnsureLoaded() {
        if (attempted) return loaded;
        attempted = true;

        wchar_t path[MAX_PATH] = {};
        DWORD len = GetModuleFileNameW(nullptr, path, MAX_PATH);
        if (len == 0 || len >= MAX_PATH) return false;
        wchar_t* slash = wcsrchr(path, L'\\');
        if (!slash) return false;
        wcscpy(slash + 1, L"CxUni.fft");

        HANDLE hFile = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ, nullptr,
                                   OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
        if (hFile == INVALID_HANDLE_VALUE) return false;

        LARGE_INTEGER fileSize = {};
        if (!GetFileSizeEx(hFile, &fileSize) || fileSize.QuadPart < static_cast<LONGLONG>(kTableSize)) {
            CloseHandle(hFile);
            return false;
        }

        uint8_t* buf = static_cast<uint8_t*>(HeapAlloc(GetProcessHeap(), 0, kTableSize));
        if (!buf) {
            CloseHandle(hFile);
            return false;
        }

        DWORD bytesRead = 0;
        BOOL ok = ReadFile(hFile, buf, static_cast<DWORD>(kTableSize), &bytesRead, nullptr);
        CloseHandle(hFile);

        if (!ok || bytesRead < kTableSize) {
            HeapFree(GetProcessHeap(), 0, buf);
            return false;
        }

        // Validate CxUni.fft header: width=12, height=12, glyphBytes=18
        uint32_t gw = 0, gh = 0, gb = 0;
        memcpy(&gw, buf + 12, 4);
        memcpy(&gh, buf + 16, 4);
        memcpy(&gb, buf + 28, 4);
        if (gw != 12 || gh != 12 || gb != 18) {
            HeapFree(GetProcessHeap(), 0, buf);
            return false;
        }

        data = buf;
        loaded = true;
        return true;
    }

    int GetAdvance(wchar_t ch) const {
        if (!loaded || !data) return (ch < 128 ? 6 : 12);
        if (ch == L' ') return 4;
        uint32_t cp = static_cast<uint16_t>(ch);
        int adv = data[kHeaderSize + cp * kGlyphStride];
        if (adv <= 0 || adv > 12) adv = (cp < 128 ? 6 : 12);
        return adv;
    }

    const uint8_t* GetBits(wchar_t ch) const {
        if (!loaded || !data) return nullptr;
        uint32_t cp = static_cast<uint16_t>(ch);
        return data + kHeaderSize + cp * kGlyphStride + 1;
    }

    int MeasureWidth(const wchar_t* text) const {
        if (!text) return 0;
        int total = 0;
        for (const wchar_t* p = text; *p; ++p) {
            total += GetAdvance(*p);
        }
        return total;
    }
};

NativeFftFont g_nativeFont;

// =============================================================================
// Software 32-bit BGRA Canvas (Native CxUni.fft / SimSun text + PopTag UI)
// =============================================================================
class SoftCanvas {
public:
    HDC hdc = nullptr;
    HBITMAP hbmp = nullptr;
    HBITMAP oldBmp = nullptr;
    uint32_t* pixels = nullptr;
    int w = 0;
    int h = 0;

    ~SoftCanvas() { Destroy(); }

    bool Create(int width, int height) {
        Destroy();
        if (width <= 0 || height <= 0) return false;
        BITMAPINFO bmi = {};
        bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
        bmi.bmiHeader.biWidth = width;
        bmi.bmiHeader.biHeight = -height;
        bmi.bmiHeader.biPlanes = 1;
        bmi.bmiHeader.biBitCount = 32;
        bmi.bmiHeader.biCompression = BI_RGB;

        HDC screen = GetDC(nullptr);
        hdc = CreateCompatibleDC(screen);
        void* bits = nullptr;
        hbmp = CreateDIBSection(screen, &bmi, DIB_RGB_COLORS, &bits, nullptr, 0);
        ReleaseDC(nullptr, screen);

        if (!hdc || !hbmp || !bits) {
            Destroy();
            return false;
        }
        oldBmp = static_cast<HBITMAP>(SelectObject(hdc, hbmp));
        pixels = static_cast<uint32_t*>(bits);
        w = width;
        h = height;
        memset(pixels, 0, static_cast<size_t>(w) * static_cast<size_t>(h) * 4);
        return true;
    }

    void Destroy() {
        if (hdc && oldBmp) {
            SelectObject(hdc, oldBmp);
            oldBmp = nullptr;
        }
        if (hbmp) {
            DeleteObject(hbmp);
            hbmp = nullptr;
        }
        if (hdc) {
            DeleteDC(hdc);
            hdc = nullptr;
        }
        pixels = nullptr;
        w = h = 0;
    }

    void BlendPixel(int x, int y, uint8_t r, uint8_t g, uint8_t b, uint8_t a) {
        if (x < 0 || y < 0 || x >= w || y >= h || a == 0) return;
        uint32_t& dst = pixels[y * w + x];
        if (a == 255) {
            dst = PackBGRA(r, g, b, 255);
            return;
        }
        uint32_t da = (dst >> 24) & 0xFF;
        uint32_t dr = (dst >> 16) & 0xFF;
        uint32_t dg = (dst >> 8)  & 0xFF;
        uint32_t db = dst & 0xFF;

        uint32_t inv = 255 - a;
        uint32_t outA = a + (da * inv + 127) / 255;
        if (outA == 0) {
            dst = 0;
            return;
        }
        uint32_t outR = (r * a * 255 + dr * da * inv) / (outA * 255);
        uint32_t outG = (g * a * 255 + dg * da * inv) / (outA * 255);
        uint32_t outB = (b * a * 255 + db * da * inv) / (outA * 255);
        if (outR > 255) outR = 255;
        if (outG > 255) outG = 255;
        if (outB > 255) outB = 255;
        dst = PackBGRA(static_cast<uint8_t>(outR), static_cast<uint8_t>(outG),
                       static_cast<uint8_t>(outB), static_cast<uint8_t>(outA));
    }

    static float RoundedBoxSDF(float px, float py, float cx, float cy, float hx, float hy, float r) {
        float dx = fabsf(px - cx) - (hx - r);
        float dy = fabsf(py - cy) - (hy - r);
        float ox = dx > 0.0f ? dx : 0.0f;
        float oy = dy > 0.0f ? dy : 0.0f;
        float inside = (dx > dy ? dx : dy);
        if (inside > 0.0f) inside = 0.0f;
        return sqrtf(ox * ox + oy * oy) + inside - r;
    }

    void FillRoundedRectGrad(
        float x, float y, float rw, float rh, float radius,
        ColorRGBA topC, ColorRGBA botC,
        ColorRGBA borderC, float borderW)
    {
        if (rw <= 1.0f || rh <= 1.0f) return;
        float r = radius;
        if (r > rw * 0.5f) r = rw * 0.5f;
        if (r > rh * 0.5f) r = rh * 0.5f;
        float cx = x + rw * 0.5f;
        float cy = y + rh * 0.5f;
        float hx = rw * 0.5f;
        float hy = rh * 0.5f;

        int ix0 = ClampInt(static_cast<int>(floorf(x - 1.5f)), 0, w - 1);
        int iy0 = ClampInt(static_cast<int>(floorf(y - 1.5f)), 0, h - 1);
        int ix1 = ClampInt(static_cast<int>(ceilf(x + rw + 1.5f)), 0, w - 1);
        int iy1 = ClampInt(static_cast<int>(ceilf(y + rh + 1.5f)), 0, h - 1);

        for (int py = iy0; py <= iy1; ++py) {
            float fy = static_cast<float>(py) + 0.5f;
            float t = (fy - y) / rh;
            if (t < 0.0f) t = 0.0f;
            if (t > 1.0f) t = 1.0f;
            uint8_t fr = LerpU8(topC.r, botC.r, t);
            uint8_t fg = LerpU8(topC.g, botC.g, t);
            uint8_t fb = LerpU8(topC.b, botC.b, t);
            uint8_t fa = LerpU8(topC.a, botC.a, t);

            for (int px = ix0; px <= ix1; ++px) {
                float fx = static_cast<float>(px) + 0.5f;
                float d = RoundedBoxSDF(fx, fy, cx, cy, hx, hy, r);
                if (d > 0.75f) continue;

                float outerCov = 0.5f - d;
                if (outerCov < 0.0f) outerCov = 0.0f;
                if (outerCov > 1.0f) outerCov = 1.0f;

                if (borderW > 0.0f && borderC.a > 0) {
                    float innerCov = 0.5f - (d + borderW);
                    if (innerCov < 0.0f) innerCov = 0.0f;
                    if (innerCov > 1.0f) innerCov = 1.0f;

                    uint8_t ba = static_cast<uint8_t>(borderC.a * outerCov + 0.5f);
                    if (innerCov < 1.0f) {
                        BlendPixel(px, py, borderC.r, borderC.g, borderC.b, ba);
                    }
                    if (innerCov > 0.0f) {
                        uint8_t ia = static_cast<uint8_t>(fa * innerCov + 0.5f);
                        BlendPixel(px, py, fr, fg, fb, ia);
                    }
                } else {
                    uint8_t ia = static_cast<uint8_t>(fa * outerCov + 0.5f);
                    BlendPixel(px, py, fr, fg, fb, ia);
                }
            }
        }
    }

    enum ButtonTheme {
        kThemeBlue     = 0,  // PopTag sky-blue crystal (#0485DE -> #2AB8FE)
        kThemeOrange   = 1,  // PopTag native gold-orange (#FFB800 -> #FF8E00, matches "键盘设置"!)
        kThemeGreen    = 2,  // PopTag emerald (#1CA22A -> #4EDA40)
        kThemeRed      = 3,  // PopTag coral-red (#E24524 -> #FA7850)
        kThemeSoft     = 4,  // Subtle sky pill for light cards
        kThemeOptBlue  = 5,  // Native OptionDialog deep-blue row/button (#0866CA -> #0B7CE0)
    };

    void DrawPopTagButton(
        float x, float y, float rw, float rh, float radius,
        ButtonTheme theme, bool hover, bool down, float scale)
    {
        ColorRGBA border, topHi, bodyTop, bodyBot, botRim;
        switch (theme) {
            case kThemeOrange:
                border  = { 0x8A, 0x3D, 0x00, 255 };
                topHi   = hover ? ColorRGBA{ 0xFF, 0xF5, 0xB8, 235 } : ColorRGBA{ 0xFF, 0xE6, 0x80, 220 };
                bodyTop = down  ? ColorRGBA{ 0xD9, 0x6F, 0x00, 255 } : (hover ? ColorRGBA{ 0xFF, 0xB8, 0x20, 255 } : ColorRGBA{ 0xFF, 0xAC, 0x08, 255 });
                bodyBot = down  ? ColorRGBA{ 0xF0, 0x9C, 0x10, 255 } : (hover ? ColorRGBA{ 0xFF, 0xDF, 0x58, 255 } : ColorRGBA{ 0xFF, 0xCE, 0x28, 255 });
                botRim  = { 0xFF, 0xDC, 0x64, 180 };
                break;
            case kThemeGreen:
                border  = { 0x0D, 0x58, 0x14, 255 };
                topHi   = hover ? ColorRGBA{ 0xC4, 0xFF, 0xB8, 235 } : ColorRGBA{ 0x8A, 0xF5, 0x7A, 220 };
                bodyTop = down  ? ColorRGBA{ 0x14, 0x7D, 0x1E, 255 } : (hover ? ColorRGBA{ 0x2A, 0xBD, 0x38, 255 } : ColorRGBA{ 0x1C, 0xA2, 0x2A, 255 });
                bodyBot = down  ? ColorRGBA{ 0x2C, 0xB0, 0x36, 255 } : (hover ? ColorRGBA{ 0x6C, 0xF0, 0x56, 255 } : ColorRGBA{ 0x4E, 0xDA, 0x40, 255 });
                botRim  = { 0x72, 0xF2, 0x60, 175 };
                break;
            case kThemeRed:
                border  = { 0x78, 0x18, 0x0C, 255 };
                topHi   = hover ? ColorRGBA{ 0xFF, 0xCE, 0xBA, 235 } : ColorRGBA{ 0xFF, 0xA8, 0x8C, 215 };
                bodyTop = down  ? ColorRGBA{ 0xB8, 0x2C, 0x14, 255 } : (hover ? ColorRGBA{ 0xF8, 0x5A, 0x36, 255 } : ColorRGBA{ 0xE2, 0x45, 0x24, 255 });
                bodyBot = down  ? ColorRGBA{ 0xD8, 0x48, 0x28, 255 } : (hover ? ColorRGBA{ 0xFF, 0x92, 0x68, 255 } : ColorRGBA{ 0xFA, 0x78, 0x50, 255 });
                botRim  = { 0xFF, 0x9C, 0x78, 175 };
                break;
            case kThemeSoft:
                border  = hover ? ColorRGBA{ 0x0A, 0x6E, 0xC8, 255 } : ColorRGBA{ 0x6C, 0xA8, 0xDC, 255 };
                topHi   = { 0xFF, 0xFF, 0xFF, 220 };
                bodyTop = down  ? ColorRGBA{ 0xC8, 0xE6, 0xFC, 255 } : (hover ? ColorRGBA{ 0xE4, 0xF4, 0xFF, 255 } : ColorRGBA{ 0xF5, 0xFA, 0xFF, 255 });
                bodyBot = down  ? ColorRGBA{ 0xD8, 0xEE, 0xFF, 255 } : (hover ? ColorRGBA{ 0xCE, 0xEB, 0xFF, 255 } : ColorRGBA{ 0xDF, 0xF0, 0xFD, 255 });
                botRim  = { 0xFF, 0xFF, 0xFF, 150 };
                break;
            case kThemeOptBlue:
                border  = hover ? ColorRGBA{ 0x66, 0xDC, 0xFF, 255 } : ColorRGBA{ 0x00, 0x3C, 0x82, 255 };
                topHi   = hover ? ColorRGBA{ 0x80, 0xEC, 0xFF, 190 } : ColorRGBA{ 0x38, 0xB8, 0xFF, 130 };
                bodyTop = down  ? ColorRGBA{ 0x04, 0x48, 0x96, 255 } : (hover ? ColorRGBA{ 0x10, 0x82, 0xEA, 255 } : ColorRGBA{ 0x06, 0x5F, 0xC2, 255 });
                bodyBot = down  ? ColorRGBA{ 0x08, 0x62, 0xBC, 255 } : (hover ? ColorRGBA{ 0x26, 0xA4, 0xFF, 255 } : ColorRGBA{ 0x0B, 0x78, 0xDC, 255 });
                botRim  = { 0x48, 0xCA, 0xFF, 120 };
                break;
            case kThemeBlue:
            default:
                border  = { 0x00, 0x36, 0x71, 255 };
                topHi   = hover ? ColorRGBA{ 0x8C, 0xF0, 0xFF, 240 } : ColorRGBA{ 0x20, 0xCA, 0xF2, 235 };
                bodyTop = down  ? ColorRGBA{ 0x00, 0x5E, 0xB0, 255 } : (hover ? ColorRGBA{ 0x16, 0x9F, 0xF2, 255 } : ColorRGBA{ 0x04, 0x85, 0xDE, 255 });
                bodyBot = down  ? ColorRGBA{ 0x10, 0x8A, 0xE0, 255 } : (hover ? ColorRGBA{ 0x52, 0xD8, 0xFF, 255 } : ColorRGBA{ 0x2A, 0xB8, 0xFE, 255 });
                botRim  = { 0x58, 0xDC, 0xFF, 175 };
                break;
        }

        const float bw = (scale >= 1.5f) ? 1.5f : 1.1f;
        const float dy = down ? (0.7f * scale) : 0.0f;

        if (!down && theme != kThemeOptBlue) {
            FillRoundedRectGrad(x, y + 1.1f * scale, rw, rh, radius,
                                { 0, 20, 48, 65 }, { 0, 20, 48, 65 }, { 0, 0, 0, 0 }, 0.0f);
        }

        FillRoundedRectGrad(x, y + dy, rw, rh, radius, bodyTop, bodyBot, border, bw);

        const float inset = bw + 0.7f * scale;
        const float shineH = rh * 0.24f;
        if (rw > inset * 2.0f + 4.0f && shineH >= 2.0f) {
            ColorRGBA hiBot = { topHi.r, topHi.g, topHi.b, static_cast<uint8_t>(topHi.a / 5) };
            FillRoundedRectGrad(x + inset, y + dy + inset * 0.65f, rw - inset * 2.0f, shineH,
                                radius * 0.6f, topHi, hiBot, { 0, 0, 0, 0 }, 0.0f);
        }

        const float rimH = 1.4f * scale;
        if (rw > inset * 2.0f + 6.0f) {
            FillRoundedRectGrad(x + inset + 2.0f, y + dy + rh - bw - rimH - 0.4f, rw - (inset + 2.0f) * 2.0f, rimH,
                                rimH * 0.5f, { botRim.r, botRim.g, botRim.b, 0 }, botRim, { 0, 0, 0, 0 }, 0.0f);
        }
    }

    void DrawGearIcon(float cx, float cy, float outerR, ColorRGBA fillC, ColorRGBA outlineC) {
        const float innerR = outerR * 0.72f;
        const float holeR  = outerR * 0.34f;
        const int teeth = 8;
        int ix0 = ClampInt(static_cast<int>(floorf(cx - outerR - 2.0f)), 0, w - 1);
        int iy0 = ClampInt(static_cast<int>(floorf(cy - outerR - 2.0f)), 0, h - 1);
        int ix1 = ClampInt(static_cast<int>(ceilf(cx + outerR + 2.0f)), 0, w - 1);
        int iy1 = ClampInt(static_cast<int>(ceilf(cy + outerR + 2.0f)), 0, h - 1);

        for (int py = iy0; py <= iy1; ++py) {
            for (int px = ix0; px <= ix1; ++px) {
                float dx = (static_cast<float>(px) + 0.5f) - cx;
                float dy = (static_cast<float>(py) + 0.5f) - cy;
                float dist = sqrtf(dx * dx + dy * dy);
                if (dist > outerR + 1.8f) continue;

                float ang = atan2f(dy, dx);
                float toothWave = cosf(ang * static_cast<float>(teeth));
                float toothBlend = ClampInt(static_cast<int>((toothWave + 0.25f) * 400.0f), 0, 100) / 100.0f;
                float rEdge = innerR + (outerR - innerR) * toothBlend;

                float dShape = (dist - rEdge) > (holeR - dist) ? (dist - rEdge) : (holeR - dist);
                if (dShape > 1.5f) continue;

                float outCov = 1.25f - dShape;
                if (outCov > 1.0f) outCov = 1.0f;
                if (outCov > 0.0f && outlineC.a > 0) {
                    BlendPixel(px, py, outlineC.r, outlineC.g, outlineC.b,
                               static_cast<uint8_t>(outlineC.a * outCov + 0.5f));
                }
                float inCov = 0.5f - dShape;
                if (inCov > 1.0f) inCov = 1.0f;
                if (inCov > 0.0f) {
                    BlendPixel(px, py, fillC.r, fillC.g, fillC.b,
                               static_cast<uint8_t>(fillC.a * inCov + 0.5f));
                }
            }
        }
    }

    void SetPixelExact(int x, int y, ColorRGBA c) {
        if (x < 0 || y < 0 || x >= w || y >= h || c.a == 0) return;
        if (c.a == 255) {
            pixels[y * w + x] = PackBGRA(c.r, c.g, c.b, 255);
        } else {
            BlendPixel(x, y, c.r, c.g, c.b, c.a);
        }
    }

    void FillRectExact(int x, int y, int rw, int rh, ColorRGBA c) {
        if (rw <= 0 || rh <= 0 || c.a == 0) return;
        int x0 = ClampInt(x, 0, w);
        int y0 = ClampInt(y, 0, h);
        int x1 = ClampInt(x + rw, 0, w);
        int y1 = ClampInt(y + rh, 0, h);
        for (int py = y0; py < y1; ++py) {
            for (int px = x0; px < x1; ++px) {
                SetPixelExact(px, py, c);
            }
        }
    }

    void FillRectGradExact(int x, int y, int rw, int rh, ColorRGBA topC, ColorRGBA botC) {
        if (rw <= 0 || rh <= 0) return;
        int x0 = ClampInt(x, 0, w);
        int y0 = ClampInt(y, 0, h);
        int x1 = ClampInt(x + rw, 0, w);
        int y1 = ClampInt(y + rh, 0, h);
        float denom = (rh > 1) ? static_cast<float>(rh - 1) : 1.0f;
        for (int py = y0; py < y1; ++py) {
            float t = static_cast<float>(py - y) / denom;
            if (t < 0.0f) t = 0.0f;
            if (t > 1.0f) t = 1.0f;
            ColorRGBA c = {
                LerpU8(topC.r, botC.r, t),
                LerpU8(topC.g, botC.g, t),
                LerpU8(topC.b, botC.b, t),
                LerpU8(topC.a, botC.a, t)
            };
            for (int px = x0; px < x1; ++px) {
                SetPixelExact(px, py, c);
            }
        }
    }

    // Native 2px-chamfered PopTag button / box (pixel-exact at 800x600 logical grid)
    // Never punches transparent holes into already-painted backgrounds!
    void DrawNativeBox(int x, int y, int rw, int rh,
                       ColorRGBA bdr, ColorRGBA hiTop, ColorRGBA fillTop, ColorRGBA fillBot,
                       bool chamferTL = true, bool chamferTR = true,
                       bool chamferBL = true, bool chamferBR = true)
    {
        if (rw < 5 || rh < 5) return;
        const int tl = chamferTL ? 2 : 0;
        const int tr = chamferTR ? 2 : 0;
        const int bl = chamferBL ? 2 : 0;
        const int br = chamferBR ? 2 : 0;

        // Fill interior row-by-row, skipping outer chamfer pixels cleanly
        const float denom = (rh > 3) ? static_cast<float>(rh - 3) : 1.0f;
        for (int row = 1; row < rh - 1; ++row) {
            int rowL = 1;
            int rowR = rw - 2;
            if (row == 1) {
                if (chamferTL) rowL = 2;
                if (chamferTR) rowR = rw - 3;
            } else if (row == rh - 2) {
                if (chamferBL) rowL = 2;
                if (chamferBR) rowR = rw - 3;
            }
            if (rowR < rowL) continue;
            float t = static_cast<float>(row - 1) / denom;
            if (t < 0.0f) t = 0.0f;
            if (t > 1.0f) t = 1.0f;
            ColorRGBA fc = {
                LerpU8(fillTop.r, fillBot.r, t),
                LerpU8(fillTop.g, fillBot.g, t),
                LerpU8(fillTop.b, fillBot.b, t),
                LerpU8(fillTop.a, fillBot.a, t)
            };
            FillRectExact(x + rowL, y + row, rowR - rowL + 1, 1, fc);
        }

        // Top, bottom, left, right borders
        FillRectExact(x + tl, y, rw - tl - tr, 1, bdr);
        FillRectExact(x + bl, y + rh - 1, rw - bl - br, 1, bdr);
        FillRectExact(x, y + tl, 1, rh - tl - bl, bdr);
        FillRectExact(x + rw - 1, y + tr, 1, rh - tr - br, bdr);

        // 2px chamfer diagonal border dots
        if (chamferTL) SetPixelExact(x + 1, y + 1, bdr);
        if (chamferTR) SetPixelExact(x + rw - 2, y + 1, bdr);
        if (chamferBL) SetPixelExact(x + 1, y + rh - 2, bdr);
        if (chamferBR) SetPixelExact(x + rw - 2, y + rh - 2, bdr);

        // Inner 1px highlight bevel (matches native #2FCAFF / #39ADFF)
        if (hiTop.a > 0) {
            int hlL = x + (chamferTL ? 2 : 1);
            int hlR = x + rw - 1 - (chamferTR ? 2 : 1);
            if (hlR >= hlL) FillRectExact(hlL, y + 1, hlR - hlL + 1, 1, hiTop);
            int vT = y + (chamferTL ? 2 : 1);
            int vB = y + rh - 1 - (chamferBL ? 2 : 1);
            if (vB >= vT) FillRectExact(x + 1, vT, 1, vB - vT + 1, hiTop);
            int rT = y + (chamferTR ? 2 : 1);
            int rB = y + rh - 1 - (chamferBR ? 2 : 1);
            if (rB >= rT) FillRectExact(x + rw - 2, rT, 1, rB - rT + 1, hiTop);
            int bL = x + (chamferBL ? 2 : 1);
            int bR = x + rw - 1 - (chamferBR ? 2 : 1);
            if (bR >= bL) FillRectExact(bL, y + rh - 2, bR - bL + 1, 1, hiTop);
        }
    }

    // Exact 1:1 native COptionDialog inactive tab (matches CA.exe "游戏道具" / "综合" pixel-for-pixel)
    void DrawNativeInactiveTab(int x, int y, int rw, int rh,
                               bool roundTL, bool roundTR, bool leftShadowBevel, bool hover)
    {
        if (rw < 8 || rh < 8) return;
        const ColorRGBA bdr     = hover ? ColorRGBA{ 0x00, 0x4E, 0xB2, 255 } : ColorRGBA{ 0x00, 0x42, 0x9A, 255 };
        const ColorRGBA bdrShd  = { 0x00, 0x36, 0x88, 255 };
        const ColorRGBA hi      = hover ? ColorRGBA{ 0x24, 0xA4, 0xFA, 255 } : ColorRGBA{ 0x0B, 0x81, 0xE1, 255 };
        const ColorRGBA hiShd   = hover ? ColorRGBA{ 0x1A, 0x90, 0xEA, 255 } : ColorRGBA{ 0x0A, 0x73, 0xDB, 255 };
        const ColorRGBA fill    = hover ? ColorRGBA{ 0x10, 0x80, 0xE6, 255 } : ColorRGBA{ 0x07, 0x67, 0xCB, 255 };
        const ColorRGBA fillShd = hover ? ColorRGBA{ 0x0C, 0x70, 0xD4, 255 } : ColorRGBA{ 0x06, 0x5A, 0xC3, 255 };

        // Row y+0: top border (2px chamfer on rounded outer corners, square on tucked inner side)
        int topL = x + (roundTL ? 2 : 0);
        int topR = x + rw - 1 - (roundTR ? 2 : 0);
        for (int px = topL; px <= topR; ++px) {
            bool inShd = leftShadowBevel && (px < x + 2);
            SetPixelExact(px, y, inShd ? bdrShd : bdr);
        }

        // Row y+1: inner top highlight + chamfer border pixel
        int row1L = x + (roundTL ? 1 : 0);
        int row1R = x + rw - 1 - (roundTR ? 1 : 0);
        for (int px = row1L; px <= row1R; ++px) {
            if ((roundTL && px == x + 1) || (roundTR && px == x + rw - 2)) {
                SetPixelExact(px, y + 1, bdr);
            } else {
                bool inShd = leftShadowBevel && (px < x + 2);
                SetPixelExact(px, y + 1, inShd ? hiShd : hi);
            }
        }

        // Rows y+2 .. y+rh-1: straight vertical sides going 100% FLUSH onto content box top border!
        for (int py = y + 2; py < y + rh; ++py) {
            for (int px = x; px < x + rw; ++px) {
                if (roundTL && px == x) {
                    SetPixelExact(px, py, bdr);
                } else if (roundTL && px == x + 1) {
                    SetPixelExact(px, py, hi);
                } else if (roundTR && px == x + rw - 1) {
                    SetPixelExact(px, py, bdr);
                } else if (roundTR && px == x + rw - 2) {
                    SetPixelExact(px, py, hi);
                } else if (!roundTR && px == x + rw - 1) {
                    SetPixelExact(px, py, bdr); // crisp 1px seam divider between adjacent inactive tabs
                } else if (leftShadowBevel && px < x + 2) {
                    SetPixelExact(px, py, fillShd);
                } else {
                    SetPixelExact(px, py, fill);
                }
            }
        }
    }

    // Exact 1:1 native COptionDialog active tab (matches CA.exe "综合" / "游戏道具" active state)
    void DrawNativeActiveTab(int x, int y, int rw, int rh) {
        if (rw < 8 || rh < 8) return;
        const ColorRGBA bdr  = { 0x00, 0x39, 0xA9, 255 };
        const ColorRGBA hi   = { 0x2F, 0xCA, 0xFF, 255 };
        const ColorRGBA fill = { 0x00, 0x96, 0xFF, 255 };

        // Row y+0: top border with 2px chamfer
        FillRectExact(x + 2, y, rw - 4, 1, bdr);
        // Row y+1: top highlight + chamfer border
        SetPixelExact(x + 1, y + 1, bdr);
        FillRectExact(x + 2, y + 1, rw - 4, 1, hi);
        SetPixelExact(x + rw - 2, y + 1, bdr);
        // Rows y+2 .. y+rh-2: border + highlight + fill (seamless open bottom!)
        for (int py = y + 2; py < y + rh - 1; ++py) {
            SetPixelExact(x, py, bdr);
            SetPixelExact(x + 1, py, hi);
            FillRectExact(x + 2, py, rw - 4, 1, fill);
            SetPixelExact(x + rw - 2, py, hi);
            SetPixelExact(x + rw - 1, py, bdr);
        }
        // Row y+rh-1: erase content box inner top highlight (#2FCAFF) across active tab mouth!
        FillRectExact(x + 1, y + rh - 1, rw - 2, 1, fill);
    }

    // Exact native 12x12 CxUni.fft bitmap text renderer with 1px 8-neighbor outline (matches CA.exe 100%)
    void DrawTextNative(
        const wchar_t* text, int x, int y, int rw, int rh,
        UINT alignFlags, ColorRGBA fgColor,
        bool withOutline = true, ColorRGBA outlineColor = { 0x00, 0x56, 0xA1, 255 })
    {
        if (!text || !text[0] || rw <= 0 || rh <= 0) return;

        if (!g_nativeFont.EnsureLoaded()) {
            // Safe fallback if CxUni.fft is absent: non-antialiased 12px SimSun (same typeface family)
            DrawTextAA(text, static_cast<float>(x), static_cast<float>(y),
                       static_cast<float>(rw), static_cast<float>(rh),
                       12, false, alignFlags, fgColor, withOutline, outlineColor, true);
            return;
        }

        const int textW = g_nativeFont.MeasureWidth(text);
        int startX = x;
        if (alignFlags & DT_CENTER) {
            startX = x + (rw - textW) / 2;
        } else if (alignFlags & DT_RIGHT) {
            startX = x + rw - textW;
        }
        int startY = y;
        if (alignFlags & DT_VCENTER) {
            startY = y + (rh - 11) / 2;
        }

        auto drawPass = [&](ColorRGBA col, int dx, int dy) {
            int cx = startX;
            for (const wchar_t* p = text; *p; ++p) {
                const uint8_t* bits = g_nativeFont.GetBits(*p);
                const int adv = g_nativeFont.GetAdvance(*p);
                if (bits && *p != L' ') {
                    for (int gy = 0; gy < 12; ++gy) {
                        for (int gx = 0; gx < 12; ++gx) {
                            const int bitIdx = gy * 12 + gx;
                            if (bits[bitIdx >> 3] & (0x80 >> (bitIdx & 7))) {
                                int px = cx + gx + dx;
                                int py = startY + gy + dy;
                                if (px >= x - 1 && px <= x + rw && py >= y - 1 && py <= y + rh) {
                                    SetPixelExact(px, py, col);
                                }
                            }
                        }
                    }
                }
                cx += adv;
            }
        };

        if (withOutline && outlineColor.a > 0) {
            static const int kNbr[8][2] = {
                { -1, -1 }, { 0, -1 }, { 1, -1 },
                { -1,  0 },            { 1,  0 },
                { -1,  1 }, { 0,  1 }, { 1,  1 },
            };
            for (int k = 0; k < 8; ++k) {
                drawPass(outlineColor, kNbr[k][0], kNbr[k][1]);
            }
        }
        drawPass(fgColor, 0, 0);
    }

    void DrawTextAA(
        const wchar_t* text, float x, float y, float rw, float rh,
        int fontPx, bool bold, UINT alignFlags,
        ColorRGBA textColor, bool withShadow = false, ColorRGBA shadowColor = { 0, 38, 86, 220 },
        bool crispBitmap = false)
    {
        if (!text || !text[0] || rw <= 1.0f || rh <= 1.0f) return;
        int bx = static_cast<int>(floorf(x));
        int by = static_cast<int>(floorf(y));
        int bw = static_cast<int>(ceilf(rw)) + 4;
        int bh = static_cast<int>(ceilf(rh)) + 4;
        if (bw <= 0 || bh <= 0) return;

        SoftCanvas mask;
        if (!mask.Create(bw, bh)) return;

        HFONT hFont = CreateFontW(
            -fontPx, 0, 0, 0, bold ? FW_BOLD : FW_NORMAL,
            FALSE, FALSE, FALSE, GB2312_CHARSET,
            OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
            crispBitmap ? NONANTIALIASED_QUALITY : ANTIALIASED_QUALITY,
            DEFAULT_PITCH | FF_ROMAN, L"SimSun");
        HFONT oldFont = static_cast<HFONT>(SelectObject(mask.hdc, hFont));
        SetBkMode(mask.hdc, TRANSPARENT);
        SetTextColor(mask.hdc, RGB(255, 255, 255));

        RECT tr = { 2, 2, bw - 2, bh - 2 };
        DrawTextW(mask.hdc, text, -1, &tr, alignFlags | DT_SINGLELINE | DT_NOPREFIX);
        GdiFlush();

        SelectObject(mask.hdc, oldFont);
        DeleteObject(hFont);

        if (withShadow && shadowColor.a > 0) {
            const int offs[8][2] = {
                { -1, -1 }, { 0, -1 }, { 1, -1 },
                { -1,  0 },            { 1,  0 },
                { -1,  1 }, { 0,  1 }, { 1,  1 },
            };
            const int cnt = crispBitmap ? 8 : 4;
            const int aaOffs[4][2] = { { 1, 1 }, { 0, 1 }, { 1, 0 }, { -1, 0 } };
            for (int py = 0; py < bh; ++py) {
                for (int px = 0; px < bw; ++px) {
                    uint8_t cov = static_cast<uint8_t>((mask.pixels[py * bw + px] >> 8) & 0xFF);
                    if (cov < 20) continue;
                    uint8_t sa = static_cast<uint8_t>((static_cast<uint32_t>(cov) * shadowColor.a) / 255);
                    for (int k = 0; k < cnt; ++k) {
                        int ox = crispBitmap ? offs[k][0] : aaOffs[k][0];
                        int oy = crispBitmap ? offs[k][1] : aaOffs[k][1];
                        BlendPixel(bx + px - 2 + ox, by + py - 2 + oy,
                                   shadowColor.r, shadowColor.g, shadowColor.b, sa);
                    }
                }
            }
        }

        for (int py = 0; py < bh; ++py) {
            for (int px = 0; px < bw; ++px) {
                uint8_t cov = static_cast<uint8_t>((mask.pixels[py * bw + px] >> 8) & 0xFF);
                if (cov == 0) continue;
                uint8_t ta = static_cast<uint8_t>((static_cast<uint32_t>(cov) * textColor.a) / 255);
                BlendPixel(bx + px - 2, by + py - 2, textColor.r, textColor.g, textColor.b, ta);
            }
        }
    }
};

// =============================================================================
// Shared Control IDs (used by both Standalone Panel & Native OptionDialog 3rd Tab)
// =============================================================================
constexpr float kPanelDesignW = 440.0f;
constexpr float kPanelDesignH = 432.0f;

// Native COptionDialog exact logical pixel geometry (measured 1:1 from CA.exe 406x489 dialog)
// Tab 0 (综合): 23..103 (81px), Tab 1 (游戏道具): 104..183 inactive / 104..184 active
// Content panel outer box: 23..382 (360px) x 140..419 (280px), top border line at ry=162
constexpr int kOptBoxRelL      = 23;
constexpr int kOptBoxRelT      = 140;
constexpr int kOptBoxW         = 360;
constexpr int kOptBoxH         = 280;
constexpr int kOptTabInactRelY = 142;
constexpr int kOptTabInactW    = 80;
constexpr int kOptTabInactH    = 20; // ry=142..161, flush onto ry=162 content box top border!
constexpr int kOptTabActW      = 81;
constexpr int kOptTabActH      = 24; // ry=140..163, seamlessly erasing ry=162 border & ry=163 highlight!

enum CtrlId : int {
    kCtrlNone         = 0,
    kCtrlCloseX       = 1,
    kCtrlOptTab0      = 2, // 综合
    kCtrlOptTab1      = 3, // 游戏道具
    kCtrlOptTab2      = 4, // 画面设置
    kCtrlPreset0      = 10, // 10..17
    kCtrlEditW        = 30,
    kCtrlEditH        = 31,
    kCtrlApplyCustom  = 32,
    kCtrlModeWindow   = 40,
    kCtrlModeBorder   = 41,
    kCtrlSharpCas     = 50,
    kCtrlSharpPoint   = 51,
    kCtrlSharpLinear  = 52,
    kCtrlChkAspect    = 60,
    kCtrlChkShowBtn   = 61,
    kCtrlChkHideGame  = 62,
    kCtrlBtnReset     = 70,
    kCtrlBtnClose     = 71,
};

struct UiRectF {
    float x, y, w, h;
    bool Contains(float px, float py) const {
        return px >= x && px < x + w && py >= y && py < y + h;
    }
};

struct UiControl {
    int id;
    UiRectF r;
};

struct UiState {
    // Embedded button GPU texture (LoginStage bottom-right / optional Lobby top-right)
    IDirect3DTexture9* btnTex = nullptr;
    int btnTexW = 0;
    int btnTexH = 0;
    int btnStateKey = -1;
    bool btnDirty = true;

    // Standalone PopTag settings panel GPU texture (LoginStage / F10)
    IDirect3DTexture9* panelTex = nullptr;
    int panelTexW = 0;
    int panelTexH = 0;
    bool panelDirty = true;

    // Native COptionDialog 3rd tab button (when inactive) & full 3rd tab page (when active)
    IDirect3DTexture9* optTabTex = nullptr;
    int optTabTexW = 0;
    int optTabTexH = 0;
    int optTabHoverKey = -1;

    IDirect3DTexture9* optPageTex = nullptr;
    int optPageTexW = 0;
    int optPageTexH = 0;
    bool optPageDirty = true;

    // High-DPI PopTag-style cartoon arrow cursor texture
    IDirect3DTexture9* cursorTex = nullptr;
    int cursorTexSize = 0;

    // Interactive state (shared cleanly between active panel and active OptionDialog 3rd tab)
    int hoverCtrl = kCtrlNone;
    int downCtrl  = kCtrlNone;
    int focusEdit = kCtrlNone;
    wchar_t editW[8] = L"800";
    wchar_t editH[8] = L"600";
    DWORD lastCaretTick = 0;
    bool caretVisible = true;
    bool optTab2Hover = false;

    // Standalone panel layout cache
    float panelX = 0.0f;
    float panelY = 0.0f;
    float panelW = 0.0f;
    float panelH = 0.0f;
    float panelScale = 1.0f;
    UiControl ctrls[24] = {};
    int ctrlCount = 0;

    // Native COptionDialog embedded 3rd tab page layout cache (in physical client pixels & logical design coords)
    float optPageX = 0.0f;
    float optPageY = 0.0f;
    float optPageW = 0.0f;
    float optPageH = 0.0f;
    float optDesignW = static_cast<float>(kOptBoxW);
    float optDesignH = static_cast<float>(kOptBoxH);
    UiControl optCtrls[26] = {};
    int optCtrlCount = 0;
};

UiState g_ui;

void SafeReleaseTex(IDirect3DTexture9*& tex) {
    if (tex) {
        tex->Release();
        tex = nullptr;
    }
}

bool UploadCanvasToTexture(IDirect3DDevice9* dev, const SoftCanvas& canvas,
                           IDirect3DTexture9*& tex, int& texW, int& texH)
{
    if (!dev || !canvas.pixels || canvas.w <= 0 || canvas.h <= 0) return false;
    if (!tex || texW != canvas.w || texH != canvas.h) {
        SafeReleaseTex(tex);
        HRESULT hr = dev->CreateTexture(
            static_cast<UINT>(canvas.w), static_cast<UINT>(canvas.h),
            1, 0, D3DFMT_A8R8G8B8, D3DPOOL_MANAGED, &tex, nullptr);
        if (FAILED(hr) || !tex) {
            texW = texH = 0;
            return false;
        }
        texW = canvas.w;
        texH = canvas.h;
    }
    D3DLOCKED_RECT lr = {};
    if (FAILED(tex->LockRect(0, &lr, nullptr, 0))) return false;
    for (int y = 0; y < canvas.h; ++y) {
        memcpy(static_cast<uint8_t*>(lr.pBits) + y * lr.Pitch,
               canvas.pixels + y * canvas.w,
               static_cast<size_t>(canvas.w) * 4);
    }
    tex->UnlockRect(0);
    return true;
}

void DrawTexturedQuad(IDirect3DDevice9* dev, IDirect3DTexture9* tex,
                      float x, float y, float w, float h, DWORD color = 0xFFFFFFFF)
{
    if (!dev || !tex || w <= 0.0f || h <= 0.0f) return;
    const float x0 = floorf(x) - 0.5f;
    const float y0 = floorf(y) - 0.5f;
    const float x1 = x0 + floorf(w);
    const float y1 = y0 + floorf(h);
    const QuadVert v[4] = {
        { x0, y0, 0.0f, 1.0f, color, 0.0f, 0.0f },
        { x1, y0, 0.0f, 1.0f, color, 1.0f, 0.0f },
        { x1, y1, 0.0f, 1.0f, color, 1.0f, 1.0f },
        { x0, y1, 0.0f, 1.0f, color, 0.0f, 1.0f },
    };
    dev->SetPixelShader(nullptr);
    dev->SetVertexShader(nullptr);
    dev->SetFVF(D3DFVF_XYZRHW | D3DFVF_DIFFUSE | D3DFVF_TEX1);
    dev->SetTexture(0, tex);
    dev->SetSamplerState(0, D3DSAMP_MAGFILTER, D3DTEXF_POINT);
    dev->SetSamplerState(0, D3DSAMP_MINFILTER, D3DTEXF_POINT);
    dev->SetSamplerState(0, D3DSAMP_ADDRESSU, D3DTADDRESS_CLAMP);
    dev->SetSamplerState(0, D3DSAMP_ADDRESSV, D3DTADDRESS_CLAMP);
    dev->SetRenderState(D3DRS_ALPHABLENDENABLE, TRUE);
    dev->SetRenderState(D3DRS_SRCBLEND, D3DBLEND_SRCALPHA);
    dev->SetRenderState(D3DRS_DESTBLEND, D3DBLEND_INVSRCALPHA);
    dev->SetRenderState(D3DRS_ALPHATESTENABLE, FALSE);
    dev->SetTextureStageState(0, D3DTSS_COLOROP, D3DTOP_MODULATE);
    dev->SetTextureStageState(0, D3DTSS_COLORARG1, D3DTA_TEXTURE);
    dev->SetTextureStageState(0, D3DTSS_COLORARG2, D3DTA_DIFFUSE);
    dev->SetTextureStageState(0, D3DTSS_ALPHAOP, D3DTOP_MODULATE);
    dev->SetTextureStageState(0, D3DTSS_ALPHAARG1, D3DTA_TEXTURE);
    dev->SetTextureStageState(0, D3DTSS_ALPHAARG2, D3DTA_DIFFUSE);
    dev->DrawPrimitiveUP(D3DPT_TRIANGLEFAN, 2, v, sizeof(QuadVert));
}

void DrawSolidRect(IDirect3DDevice9* dev, float x, float y, float w, float h, DWORD argb) {
    const float x0 = x - 0.5f;
    const float y0 = y - 0.5f;
    const float x1 = x + w - 0.5f;
    const float y1 = y + h - 0.5f;
    const QuadVert v[4] = {
        { x0, y0, 0.0f, 1.0f, argb, 0.0f, 0.0f },
        { x1, y0, 0.0f, 1.0f, argb, 0.0f, 0.0f },
        { x1, y1, 0.0f, 1.0f, argb, 0.0f, 0.0f },
        { x0, y1, 0.0f, 1.0f, argb, 0.0f, 0.0f },
    };
    dev->SetPixelShader(nullptr);
    dev->SetVertexShader(nullptr);
    dev->SetFVF(D3DFVF_XYZRHW | D3DFVF_DIFFUSE | D3DFVF_TEX1);
    dev->SetTexture(0, nullptr);
    dev->SetRenderState(D3DRS_ALPHABLENDENABLE, TRUE);
    dev->SetRenderState(D3DRS_SRCBLEND, D3DBLEND_SRCALPHA);
    dev->SetRenderState(D3DRS_DESTBLEND, D3DBLEND_INVSRCALPHA);
    dev->SetTextureStageState(0, D3DTSS_COLOROP, D3DTOP_SELECTARG1);
    dev->SetTextureStageState(0, D3DTSS_COLORARG1, D3DTA_DIFFUSE);
    dev->SetTextureStageState(0, D3DTSS_ALPHAOP, D3DTOP_SELECTARG1);
    dev->SetTextureStageState(0, D3DTSS_ALPHAARG1, D3DTA_DIFFUSE);
    dev->DrawPrimitiveUP(D3DPT_TRIANGLEFAN, 2, v, sizeof(QuadVert));
}

void SyncEditBuffersFromConfig() {
    swprintf(g_ui.editW, 8, L"%d", g_cfg.width);
    swprintf(g_ui.editH, 8, L"%d", g_cfg.height);
}

int ParseUIntW(const wchar_t* s) {
    int val = 0;
    if (!s) return 0;
    while (*s) {
        if (*s >= L'0' && *s <= L'9') {
            if (val < 100000) val = val * 10 + (*s - L'0');
        }
        ++s;
    }
    return val;
}

void ApplyCustomResolutionFromEdits() {
    int w = ClampInt(ParseUIntW(g_ui.editW), kMinResW, kMaxResW);
    int h = ClampInt(ParseUIntW(g_ui.editH), kMinResH, kMaxResH);
    g_cfg.width = w;
    g_cfg.height = h;
    g_cfg.borderless = 0;
    SyncEditBuffersFromConfig();
    SaveConfig();
    ApplyDisplayGeometry(g_st.hwndMain);
    g_ui.panelDirty = true;
    g_ui.optPageDirty = true;
}

void ActivateControl(int id) {
    if (id == kCtrlCloseX || id == kCtrlBtnClose) {
        UI_ClosePanel();
        return;
    }
    if (id >= kCtrlPreset0 && id < kCtrlPreset0 + kPresetCount) {
        int idx = id - kCtrlPreset0;
        g_cfg.width = kPresets[idx].width;
        g_cfg.height = kPresets[idx].height;
        g_cfg.borderless = 0;
        g_ui.focusEdit = kCtrlNone;
        SyncEditBuffersFromConfig();
        SaveConfig();
        ApplyDisplayGeometry(g_st.hwndMain);
        g_ui.panelDirty = true;
        g_ui.optPageDirty = true;
        return;
    }
    if (id == kCtrlEditW || id == kCtrlEditH) {
        g_ui.focusEdit = id;
        g_ui.lastCaretTick = GetTickCount();
        g_ui.caretVisible = true;
        g_ui.panelDirty = true;
        g_ui.optPageDirty = true;
        return;
    }
    g_ui.focusEdit = kCtrlNone;

    if (id == kCtrlApplyCustom) {
        ApplyCustomResolutionFromEdits();
    } else if (id == kCtrlModeWindow) {
        if (g_cfg.borderless != 0) {
            g_cfg.borderless = 0;
            SaveConfig();
            ApplyDisplayGeometry(g_st.hwndMain);
        }
        g_ui.panelDirty = true;
        g_ui.optPageDirty = true;
    } else if (id == kCtrlModeBorder) {
        if (g_cfg.borderless == 0) {
            g_cfg.borderless = 1;
            SaveConfig();
            ApplyDisplayGeometry(g_st.hwndMain);
        }
        g_ui.panelDirty = true;
        g_ui.optPageDirty = true;
    } else if (id == kCtrlSharpCas || id == kCtrlSharpPoint || id == kCtrlSharpLinear) {
        g_cfg.sharpMode = id - kCtrlSharpCas;
        SaveConfig();
        g_ui.panelDirty = true;
        g_ui.optPageDirty = true;
    } else if (id == kCtrlChkAspect) {
        g_cfg.keepAspect = g_cfg.keepAspect ? 0 : 1;
        SaveConfig();
        ApplyDisplayGeometry(g_st.hwndMain);
        g_ui.panelDirty = true;
        g_ui.optPageDirty = true;
    } else if (id == kCtrlChkShowBtn) {
        g_cfg.showBtn = g_cfg.showBtn ? 0 : 1;
        SaveConfig();
        g_ui.btnDirty = true;
        g_ui.panelDirty = true;
        g_ui.optPageDirty = true;
    } else if (id == kCtrlChkHideGame) {
        g_cfg.hideBtnInGame = g_cfg.hideBtnInGame ? 0 : 1;
        SaveConfig();
        g_ui.panelDirty = true;
        g_ui.optPageDirty = true;
    } else if (id == kCtrlBtnReset) {
        ResetConfigToDefault();
        SyncEditBuffersFromConfig();
        g_ui.btnDirty = true;
        g_ui.panelDirty = true;
        g_ui.optPageDirty = true;
    }
}

// =============================================================================
// Native COptionDialog 3rd Tab ("画面设置") Pixel-Exact Geometry & Rendering
// Rendered directly onto 800x600 gameRT using native CxUni.fft 12x12 font so
// tab seams, borders, colors, and upscaling match native COptionDialog 100%!
// =============================================================================
void GetOptionDialogLogicalBounds(float& outL, float& outT, float& outW, float& outH) {
    int l = g_st.optDlgRect.left;
    int t = g_st.optDlgRect.top;
    int w = g_st.optDlgRect.right - g_st.optDlgRect.left;
    int h = g_st.optDlgRect.bottom - g_st.optDlgRect.top;
    if (w < 300 || w > 600) { l = 197; w = 406; }
    if (h < 350 || h > 560) { t = 55;  h = 489; }
    outL = static_cast<float>(l);
    outT = static_cast<float>(t);
    outW = static_cast<float>(w);
    outH = static_cast<float>(h);
}

void GetOptionTab2LogicalRect(int& outX, int& outY, int& outW, int& outH) {
    float dl, dt, dw, dh;
    GetOptionDialogLogicalBounds(dl, dt, dw, dh);
    // Both inactive and active native Tab 1 end at rx=183!
    // When Tab 0 is active (Tab 1 inactive), start at rx=182 (w=82) to cleanly square off Tab 1's 2px top-right corner
    // so Tab 1 and Tab 2 meet as one continuous flush bar with zero cyan notch; when Tab 1 is active, start at rx=184 (w=80)!
    const bool patchTab1Corner = (g_st.optDlgCurTab == 0);
    outX = static_cast<int>(dl) + (patchTab1Corner ? 182 : 184);
    outY = static_cast<int>(dt) + kOptTabInactRelY;
    outW = patchTab1Corner ? (kOptTabInactW + 2) : kOptTabInactW;
    outH = kOptTabInactH;
}

void GetOptionTab2ClientRect(float& outX, float& outY, float& outW, float& outH) {
    float dl, dt, dw, dh;
    GetOptionDialogLogicalBounds(dl, dt, dw, dh);
    float x0, y0, x1, y1;
    LogicalToClient(dl + 184.0f, dt + static_cast<float>(kOptTabInactRelY), x0, y0);
    LogicalToClient(dl + 184.0f + static_cast<float>(kOptTabInactW), dt + static_cast<float>(kOptTabInactRelY + kOptTabInactH), x1, y1);
    outX = floorf(x0 + 0.5f);
    outY = floorf(y0 + 0.5f);
    outW = floorf((x1 - x0) + 0.5f);
    outH = floorf((y1 - y0) + 0.5f);
    if (outW < 40.0f) outW = 40.0f;
    if (outH < 14.0f) outH = 14.0f;
}

void ComputeOptionPageLayout() {
    float dl, dt, dw, dh;
    GetOptionDialogLogicalBounds(dl, dt, dw, dh);

    const float relL = static_cast<float>(kOptBoxRelL);
    const float relT = static_cast<float>(kOptBoxRelT);
    g_ui.optDesignW = static_cast<float>(kOptBoxW);
    g_ui.optDesignH = static_cast<float>(kOptBoxH);

    float x0, y0, x1, y1;
    LogicalToClient(dl + relL, dt + relT, x0, y0);
    LogicalToClient(dl + relL + g_ui.optDesignW, dt + relT + g_ui.optDesignH, x1, y1);
    g_ui.optPageX = floorf(x0 + 0.5f);
    g_ui.optPageY = floorf(y0 + 0.5f);
    g_ui.optPageW = floorf((x1 - x0) + 0.5f);
    g_ui.optPageH = floorf((y1 - y0) + 0.5f);

    g_ui.optCtrlCount = 0;
    auto add = [](int id, float x, float y, float w, float h) {
        if (g_ui.optCtrlCount < 26) {
            g_ui.optCtrls[g_ui.optCtrlCount++] = { id, { x, y, w, h } };
        }
    };

    // 3 exact native-aligned tabs across top (zero pixel gap!)
    add(kCtrlOptTab0,   0.0f, 2.0f, 81.0f, 20.0f);
    add(kCtrlOptTab1,  81.0f, 2.0f, 80.0f, 20.0f);
    add(kCtrlOptTab2, 161.0f, 0.0f, 81.0f, 23.0f);

    // Row 1 & 2: 8 resolution presets (2x4 grid inside native inner card 11..348)
    for (int i = 0; i < kPresetCount; ++i) {
        int col = i % 4;
        int row = i / 4;
        add(kCtrlPreset0 + i, 18.0f + col * 82.0f, 40.0f + row * 26.0f, 78.0f, 22.0f);
    }

    // Row 3: Custom W x H + Apply
    add(kCtrlEditW,       90.0f,  95.0f,  64.0f, 22.0f);
    add(kCtrlEditH,      170.0f,  95.0f,  64.0f, 22.0f);
    add(kCtrlApplyCustom, 239.0f, 95.0f, 103.0f, 22.0f);

    // Row 4: Display Mode
    add(kCtrlModeWindow,  90.0f, 123.0f, 124.0f, 22.0f);
    add(kCtrlModeBorder, 218.0f, 123.0f, 124.0f, 22.0f);

    // Row 5: Quality / Sharpness
    add(kCtrlSharpCas,     90.0f, 151.0f, 81.0f, 22.0f);
    add(kCtrlSharpPoint,  175.0f, 151.0f, 81.0f, 22.0f);
    add(kCtrlSharpLinear, 260.0f, 151.0f, 82.0f, 22.0f);

    // Row 6: Keep 4:3 Aspect Checkbox
    add(kCtrlChkAspect,   90.0f, 179.0f, 252.0f, 21.0f);

    // Row 7: Optional Lobby Quick Button Checkbox
    add(kCtrlChkShowBtn,  90.0f, 205.0f, 252.0f, 21.0f);

    // Row 8: Reset Default Button
    add(kCtrlBtnReset,   228.0f, 237.0f, 114.0f, 22.0f);
}

int HitTestOptionPageControl(int clientX, int clientY) {
    if (!g_st.optDlgVisible || !g_st.optTabActive) return kCtrlNone;
    if (g_ui.optPageW <= 1.0f || g_ui.optPageH <= 1.0f) return kCtrlNone;
    float lx = (static_cast<float>(clientX) - g_ui.optPageX) * (g_ui.optDesignW / g_ui.optPageW);
    float ly = (static_cast<float>(clientY) - g_ui.optPageY) * (g_ui.optDesignH / g_ui.optPageH);
    if (lx < 0.0f || ly < 0.0f || lx >= g_ui.optDesignW || ly >= g_ui.optDesignH) return kCtrlNone;
    for (int i = 0; i < g_ui.optCtrlCount; ++i) {
        if (g_ui.optCtrls[i].r.Contains(lx, ly)) return g_ui.optCtrls[i].id;
    }
    return kCtrlNone;
}

bool PointInOptionPageContent(int clientX, int clientY) {
    if (!g_st.optDlgVisible || !g_st.optTabActive) return false;
    return clientX >= g_ui.optPageX && clientX < g_ui.optPageX + g_ui.optPageW &&
           clientY >= g_ui.optPageY && clientY < g_ui.optPageY + g_ui.optPageH;
}

bool PointInOptionTab2(int clientX, int clientY) {
    if (!g_st.optDlgVisible) return false;
    float x, y, w, h;
    GetOptionTab2ClientRect(x, y, w, h);
    return clientX >= x && clientX < x + w && clientY >= y && clientY < y + h;
}

void EnsureOptionInactiveTabTexture(IDirect3DDevice9* dev) {
    const bool patchTab1Corner = (g_st.optDlgCurTab == 0);
    const int tw = patchTab1Corner ? (kOptTabInactW + 2) : kOptTabInactW;
    const int key = (g_ui.optTab2Hover ? 1 : 0) | (patchTab1Corner ? 2 : 0);
    if (g_ui.optTabTex && g_ui.optTabTexW == tw &&
        g_ui.optTabTexH == kOptTabInactH && g_ui.optTabHoverKey == key)
    {
        return;
    }
    SoftCanvas c;
    if (!c.Create(tw, kOptTabInactH)) return;

    const int tabOffX = patchTab1Corner ? 2 : 0;
    if (patchTab1Corner) {
        // Fill the 3 chamfer pixels on native inactive Tab 1's top-right corner (rx=182..183, ry=142..143)
        // so Tab 1 and Tab 2 connect as a single flush bar without any cyan notch!
        c.SetPixelExact(0, 0, { 0x00, 0x42, 0x9A, 255 });
        c.SetPixelExact(1, 0, { 0x00, 0x42, 0x9A, 255 });
        c.SetPixelExact(0, 1, { 0x0B, 0x81, 0xE1, 255 });
        c.SetPixelExact(1, 1, { 0x00, 0x42, 0x9A, 255 });
    }

    // Exact 1:1 native COptionDialog inactive tab (flush on left against Tab 1, flush on bottom onto ry=162)
    c.DrawNativeInactiveTab(tabOffX, 0, kOptTabInactW, kOptTabInactH,
                            /*roundTL=*/false, /*roundTR=*/true, /*leftShadowBevel=*/true, g_ui.optTab2Hover);

    // Exact native CxUni.fft 12x12 font + 1px 8-neighbor outline (matches "综合" & "游戏道具" 100%)
    c.DrawTextNative(L"画面设置", tabOffX, 5, kOptTabInactW, 12, DT_CENTER,
                     g_ui.optTab2Hover ? ColorRGBA{ 0xA7, 0xF2, 0xFF, 255 } : ColorRGBA{ 0x10, 0x8A, 0xE9, 255 },
                     true,
                     g_ui.optTab2Hover ? ColorRGBA{ 0x00, 0x59, 0xBD, 255 } : ColorRGBA{ 0x04, 0x38, 0x8D, 255 });

    if (UploadCanvasToTexture(dev, c, g_ui.optTabTex, g_ui.optTabTexW, g_ui.optTabTexH)) {
        g_ui.optTabHoverKey = key;
    }
}

void DrawNativeOptBtnExact(SoftCanvas& c, int x, int y, int rw, int rh,
                           bool active, bool hover, bool down, const wchar_t* text)
{
    ColorRGBA bdr, hi, topC, botC, fg, outC;
    if (active) {
        // Native PopTag gold-orange button (matches "键盘设置" / "阻止名单"!)
        bdr  = { 0x7A, 0x38, 0x00, 255 };
        hi   = hover ? ColorRGBA{ 0xFF, 0xF4, 0xA8, 255 } : ColorRGBA{ 0xFF, 0xE2, 0x6C, 255 };
        topC = down  ? ColorRGBA{ 0xD8, 0x74, 0x00, 255 } : (hover ? ColorRGBA{ 0xFF, 0xC8, 0x24, 255 } : ColorRGBA{ 0xFF, 0xBA, 0x08, 255 });
        botC = down  ? ColorRGBA{ 0xEC, 0x98, 0x10, 255 } : (hover ? ColorRGBA{ 0xFF, 0xA6, 0x12, 255 } : ColorRGBA{ 0xF4, 0x92, 0x00, 255 });
        fg   = { 0xFF, 0xFF, 0xFF, 255 };
        outC = { 0x8A, 0x3E, 0x00, 255 };
    } else {
        // Native PopTag deep-blue button (matches COptionDialog row/button palette)
        bdr  = hover ? ColorRGBA{ 0x16, 0x9C, 0xF8, 255 } : ColorRGBA{ 0x00, 0x3A, 0x84, 255 };
        hi   = hover ? ColorRGBA{ 0x62, 0xDA, 0xFF, 255 } : ColorRGBA{ 0x20, 0x98, 0xF2, 255 };
        topC = down  ? ColorRGBA{ 0x00, 0x4E, 0xA6, 255 } : (hover ? ColorRGBA{ 0x10, 0x84, 0xEC, 255 } : ColorRGBA{ 0x02, 0x6C, 0xD8, 255 });
        botC = down  ? ColorRGBA{ 0x04, 0x60, 0xBE, 255 } : (hover ? ColorRGBA{ 0x08, 0x72, 0xDC, 255 } : ColorRGBA{ 0x00, 0x5C, 0xC2, 255 });
        fg   = hover ? ColorRGBA{ 0xFF, 0xFF, 0xFF, 255 } : ColorRGBA{ 0xA7, 0xEC, 0xFF, 255 };
        outC = { 0x00, 0x42, 0x8C, 255 };
    }

    c.DrawNativeBox(x, y, rw, rh, bdr, hi, topC, botC, true, true, true, true);
    int ty = y + (rh - 11) / 2 + (down ? 1 : 0);
    c.DrawTextNative(text, x + 1, ty, rw - 2, 12, DT_CENTER, fg, true, outC);
}

void DrawNativeOptCheckboxExact(SoftCanvas& c, int x, int y, int rw, int rh,
                                bool checked, bool hover, const wchar_t* label)
{
    const int box = 13;
    const int bx = x + 6;
    const int by = y + (rh - box) / 2;

    // Native PopTag square blue checkbox (matches "自动准备" / "窗口化模式" checkboxes!)
    ColorRGBA bdr  = hover ? ColorRGBA{ 0x7E, 0xE6, 0xFF, 255 } : ColorRGBA{ 0x00, 0x3A, 0x84, 255 };
    ColorRGBA hi   = { 0x4C, 0xCA, 0xFF, 255 };
    ColorRGBA topC = checked ? ColorRGBA{ 0x26, 0xB4, 0xFF, 255 } : ColorRGBA{ 0x10, 0x86, 0xE8, 255 };
    ColorRGBA botC = checked ? ColorRGBA{ 0x08, 0x8C, 0xEC, 255 } : ColorRGBA{ 0x04, 0x68, 0xCA, 255 };
    c.DrawNativeBox(bx, by, box, box, bdr, hi, topC, botC, false, false, false, false);

    if (checked) {
        // Crisp native pixel checkmark inside 13x13 box
        const ColorRGBA chk = { 255, 255, 255, 255 };
        const ColorRGBA shd = { 0x00, 0x44, 0x94, 255 };
        static const int kPts[][2] = {
            { 3, 6 }, { 4, 7 }, { 5, 8 }, { 6, 7 }, { 7, 6 }, { 8, 5 }, { 9, 4 },
            { 3, 7 }, { 4, 8 }, { 5, 9 }, { 6, 8 }, { 7, 7 }, { 8, 6 }, { 9, 5 },
        };
        for (const auto& p : kPts) {
            c.SetPixelExact(bx + p[0], by + p[1] + 1, shd);
        }
        for (const auto& p : kPts) {
            c.SetPixelExact(bx + p[0], by + p[1], chk);
        }
    }

    int ty = y + (rh - 11) / 2;
    c.DrawTextNative(label, bx + box + 6, ty, rw - (box + 14), 12, DT_LEFT,
                     hover ? ColorRGBA{ 255, 255, 255, 255 } : ColorRGBA{ 0xA8, 0xEE, 0xFF, 255 },
                     true, { 0x00, 0x4E, 0x9E, 255 });
}

void EnsureOptionActivePageTexture(IDirect3DDevice9* dev) {
    ComputeOptionPageLayout();

    if (g_ui.focusEdit != kCtrlNone) {
        DWORD now = GetTickCount();
        if (now - g_ui.lastCaretTick >= 500) {
            g_ui.lastCaretTick = now;
            g_ui.caretVisible = !g_ui.caretVisible;
            g_ui.optPageDirty = true;
        }
    }

    if (!g_ui.optPageDirty && g_ui.optPageTex &&
        g_ui.optPageTexW == kOptBoxW && g_ui.optPageTexH == kOptBoxH)
    {
        return;
    }

    SoftCanvas c;
    if (!c.Create(kOptBoxW, kOptBoxH)) return;

    const ColorRGBA kBorderDark = { 0x00, 0x39, 0xA9, 255 };
    const ColorRGBA kInnerHi    = { 0x2F, 0xCA, 0xFF, 255 };
    const ColorRGBA kPanelFill  = { 0x00, 0x96, 0xFF, 255 };

    // 1. Exact native outer bright-blue content box (y = 22..279, matching native ry = 162..419)
    // Top-left is square so Tab 0 sits 100% flush on x=0; top-right & bottom corners have native 2px chamfer
    c.DrawNativeBox(0, 22, kOptBoxW, kOptBoxH - 22,
                    kBorderDark, kInnerHi, kPanelFill, kPanelFill,
                    /*chamferTL=*/false, /*chamferTR=*/true, /*chamferBL=*/true, /*chamferBR=*/true);

    // 2. Three pixel-exact seamless native tabs across top (y = 0..23)
    // Tab 0 ("综合", inactive: x=0..80, y=2..21, flush onto y=22 border)
    const bool hov0 = (g_ui.hoverCtrl == kCtrlOptTab0);
    c.DrawNativeInactiveTab(0, 2, 81, 20, /*roundTL=*/true, /*roundTR=*/false, /*leftShadowBevel=*/false, hov0);
    c.DrawTextNative(L"综合", 0, 7, 81, 12, DT_CENTER,
                     hov0 ? ColorRGBA{ 0xA7, 0xF2, 0xFF, 255 } : ColorRGBA{ 0x10, 0x8A, 0xE9, 255 },
                     true, hov0 ? ColorRGBA{ 0x00, 0x59, 0xBD, 255 } : ColorRGBA{ 0x04, 0x38, 0x8D, 255 });

    // Tab 1 ("游戏道具", inactive: x=81..160, y=2..21, tucked between Tab 0 and active Tab 2 with ZERO gap!)
    const bool hov1 = (g_ui.hoverCtrl == kCtrlOptTab1);
    c.DrawNativeInactiveTab(81, 2, 80, 20, /*roundTL=*/false, /*roundTR=*/false, /*leftShadowBevel=*/true, hov1);
    // Exact 2px right-side cast shadow next to active Tab 2 (matches native Tab 0 right-side shadow when Tab 1 is active!)
    c.FillRectExact(159, 2, 2, 1, { 0x00, 0x36, 0x88, 255 });
    c.FillRectExact(159, 3, 2, 1, hov1 ? ColorRGBA{ 0x1A, 0x90, 0xEA, 255 } : ColorRGBA{ 0x0A, 0x73, 0xDB, 255 });
    c.FillRectExact(159, 4, 2, 18, hov1 ? ColorRGBA{ 0x0C, 0x70, 0xD4, 255 } : ColorRGBA{ 0x06, 0x5A, 0xC3, 255 });
    c.DrawTextNative(L"游戏道具", 81, 7, 80, 12, DT_CENTER,
                     hov1 ? ColorRGBA{ 0xA7, 0xF2, 0xFF, 255 } : ColorRGBA{ 0x10, 0x8A, 0xE9, 255 },
                     true, hov1 ? ColorRGBA{ 0x00, 0x59, 0xBD, 255 } : ColorRGBA{ 0x04, 0x38, 0x8D, 255 });

    // Tab 2 ("画面设置", active: x=161..241, y=0..23, seamlessly merging into #0096FF content box!)
    c.DrawNativeActiveTab(161, 0, kOptTabActW, kOptTabActH);
    c.DrawTextNative(L"画面设置", 161, 6, kOptTabActW, 12, DT_CENTER,
                     { 0xA7, 0xF2, 0xFF, 255 }, true, { 0x00, 0x59, 0xBD, 255 });

    // 3. Native inner dark-blue container card (exact match to native COptionDialog rx=34..371 inner card!)
    // Outer 1px bright bevel #39ADFF + inner 1px dark border #004084 + deep blue fill #004D9F
    c.DrawNativeBox(10, 32, kOptBoxW - 20, kOptBoxH - 42,
                    { 0x39, 0xAD, 0xFF, 255 }, { 0, 0, 0, 0 },
                    { 0x00, 0x4D, 0x9F, 255 }, { 0x00, 0x4D, 0x9F, 255 },
                    true, true, true, true);
    c.DrawNativeBox(11, 33, kOptBoxW - 22, kOptBoxH - 44,
                    { 0x00, 0x40, 0x84, 255 }, { 0, 0, 0, 0 },
                    { 0x00, 0x4D, 0x9F, 255 }, { 0x00, 0x48, 0x96, 255 },
                    true, true, true, true);

    // Helper: native COptionDialog left-column label cell (matches "热键" / "自动准备" / "背景音乐")
    auto drawRowLabel = [&](int ry, int rh, const wchar_t* title) {
        c.DrawNativeBox(18, ry, 68, rh,
                        { 0x00, 0x3A, 0x82, 255 }, { 0x16, 0x88, 0xE8, 255 },
                        { 0x00, 0x68, 0xD9, 255 }, { 0x00, 0x5E, 0xC8, 255 },
                        false, false, false, false);
        c.DrawTextNative(title, 20, ry + (rh - 11) / 2, 64, 12, DT_CENTER,
                         { 0x8A, 0xD7, 0xFF, 255 }, true, { 0x00, 0x56, 0xA1, 255 });
    };

    // Row 1 & 2: 8 Resolution Presets (2x4 grid)
    for (int i = 0; i < kPresetCount; ++i) {
        int id = kCtrlPreset0 + i;
        int col = i % 4;
        int row = i / 4;
        int bx = 18 + col * 82;
        int by = 40 + row * 26;
        bool active = (!g_cfg.borderless && g_cfg.width == kPresets[i].width && g_cfg.height == kPresets[i].height);
        DrawNativeOptBtnExact(c, bx, by, 78, 22, active, g_ui.hoverCtrl == id, g_ui.downCtrl == id, kPresets[i].label);
    }

    // Subtle horizontal separator between presets and settings rows
    c.FillRectExact(18, 91, 324, 1, { 0x00, 0x3A, 0x82, 255 });

    // Row 3: Custom Resolution
    drawRowLabel(95, 22, L"自定义");
    auto drawEdit = [&](int id, int ex, const wchar_t* val) {
        bool foc = (g_ui.focusEdit == id);
        bool hov = (g_ui.hoverCtrl == id);
        ColorRGBA bdr = foc ? ColorRGBA{ 0xFF, 0xB8, 0x00, 255 }
                            : (hov ? ColorRGBA{ 0x66, 0xDC, 0xFF, 255 } : ColorRGBA{ 0x00, 0x3A, 0x82, 255 });
        c.DrawNativeBox(ex, 95, 64, 22, bdr,
                        foc ? ColorRGBA{ 0xFF, 0xD8, 0x60, 255 } : ColorRGBA{ 0xD0, 0xEC, 0xFF, 255 },
                        { 255, 255, 255, 255 }, { 0xF0, 0xF8, 0xFF, 255 },
                        false, false, false, false);
        wchar_t disp[12];
        if (foc && g_ui.caretVisible) swprintf(disp, 12, L"%s|", val);
        else swprintf(disp, 12, L"%s", val);
        c.DrawTextNative(disp, ex + 2, 95 + 5, 60, 12, DT_CENTER,
                         { 0x04, 0x2A, 0x5E, 255 }, false);
    };
    drawEdit(kCtrlEditW, 90, g_ui.editW);
    c.DrawTextNative(L"×", 154, 100, 16, 12, DT_CENTER, { 0xA7, 0xF2, 0xFF, 255 }, true, { 0x00, 0x42, 0x8C, 255 });
    drawEdit(kCtrlEditH, 170, g_ui.editH);
    DrawNativeOptBtnExact(c, 239, 95, 103, 22, true,
                          g_ui.hoverCtrl == kCtrlApplyCustom, g_ui.downCtrl == kCtrlApplyCustom, L"应用");

    // Row 4: Display Mode
    drawRowLabel(123, 22, L"显示模式");
    DrawNativeOptBtnExact(c, 90,  123, 124, 22, g_cfg.borderless == 0,
                          g_ui.hoverCtrl == kCtrlModeWindow, g_ui.downCtrl == kCtrlModeWindow, L"窗口模式");
    DrawNativeOptBtnExact(c, 218, 123, 124, 22, g_cfg.borderless != 0,
                          g_ui.hoverCtrl == kCtrlModeBorder, g_ui.downCtrl == kCtrlModeBorder, L"无边框全屏(F11)");

    // Row 5: Sharpness / Quality
    drawRowLabel(151, 22, L"画质模式");
    DrawNativeOptBtnExact(c, 90,  151, 81, 22, g_cfg.sharpMode == kSharpCas,
                          g_ui.hoverCtrl == kCtrlSharpCas, g_ui.downCtrl == kCtrlSharpCas, L"超清锐化");
    DrawNativeOptBtnExact(c, 175, 151, 81, 22, g_cfg.sharpMode == kSharpPoint,
                          g_ui.hoverCtrl == kCtrlSharpPoint, g_ui.downCtrl == kCtrlSharpPoint, L"像素点对点");
    DrawNativeOptBtnExact(c, 260, 151, 82, 22, g_cfg.sharpMode == kSharpLinear,
                          g_ui.hoverCtrl == kCtrlSharpLinear, g_ui.downCtrl == kCtrlSharpLinear, L"柔和双线性");

    // Row 6: Keep 4:3 Aspect
    drawRowLabel(179, 21, L"画面比例");
    c.DrawNativeBox(90, 179, 252, 21, { 0x00, 0x3A, 0x82, 255 }, { 0x10, 0x80, 0xE2, 255 },
                    { 0x00, 0x68, 0xD9, 255 }, { 0x00, 0x60, 0xCC, 255 },
                    false, false, false, false);
    DrawNativeOptCheckboxExact(c, 90, 179, 252, 21, g_cfg.keepAspect != 0,
                               g_ui.hoverCtrl == kCtrlChkAspect, L"保持4:3原生比例(黑边不拉伸)");

    // Row 7: Optional Floating Lobby Button
    drawRowLabel(205, 21, L"快捷按钮");
    c.DrawNativeBox(90, 205, 252, 21, { 0x00, 0x3A, 0x82, 255 }, { 0x10, 0x80, 0xE2, 255 },
                    { 0x00, 0x68, 0xD9, 255 }, { 0x00, 0x60, 0xCC, 255 },
                    false, false, false, false);
    DrawNativeOptCheckboxExact(c, 90, 205, 252, 21, g_cfg.showBtn != 0,
                               g_ui.hoverCtrl == kCtrlChkShowBtn, L"大厅右上角显示快捷入口(F10)");

    // Subtle horizontal separator before bottom status row
    c.FillRectExact(18, 231, 324, 1, { 0x00, 0x3A, 0x82, 255 });

    // Row 8: Live output status + Reset default button
    wchar_t statusBuf[96];
    const float ratio = static_cast<float>(g_vp.vpW) / static_cast<float>(kLogicalW);
    swprintf(statusBuf, 96, L"当前输出: %d×%d (%.2f×)", g_vp.clientW, g_vp.clientH, ratio);
    c.DrawTextNative(statusBuf, 18, 242, 206, 12, DT_LEFT,
                     { 0xA7, 0xF2, 0xFF, 255 }, true, { 0x00, 0x44, 0x90, 255 });

    DrawNativeOptBtnExact(c, 228, 237, 114, 22, false,
                          g_ui.hoverCtrl == kCtrlBtnReset, g_ui.downCtrl == kCtrlBtnReset, L"恢复默认 800×600");

    if (UploadCanvasToTexture(dev, c, g_ui.optPageTex, g_ui.optPageTexW, g_ui.optPageTexH)) {
        g_ui.optPageDirty = false;
    }
}

// =============================================================================
// Standalone PopTag Panel (for LoginStage bottom-right button & F10 hotkey)
// =============================================================================
void ComputePanelLayout() {
    const float cw = static_cast<float>(g_vp.clientW > 0 ? g_vp.clientW : kLogicalW);
    const float ch = static_cast<float>(g_vp.clientH > 0 ? g_vp.clientH : kLogicalH);

    float maxScaleX = (cw * 0.90f) / kPanelDesignW;
    float maxScaleY = (ch * 0.88f) / kPanelDesignH;
    float ideal = (ch / 600.0f) * 0.82f;
    if (ideal < 1.0f) ideal = 1.0f;
    if (ideal > 2.25f) ideal = 2.25f;

    float sc = ideal;
    if (sc > maxScaleX) sc = maxScaleX;
    if (sc > maxScaleY) sc = maxScaleY;
    if (sc < 0.72f) sc = 0.72f;

    g_ui.panelScale = sc;
    g_ui.panelW = floorf(kPanelDesignW * sc + 0.5f);
    g_ui.panelH = floorf(kPanelDesignH * sc + 0.5f);
    g_ui.panelX = floorf((cw - g_ui.panelW) * 0.5f);
    g_ui.panelY = floorf((ch - g_ui.panelH) * 0.5f);

    g_ui.ctrlCount = 0;
    auto add = [](int id, float x, float y, float w, float h) {
        if (g_ui.ctrlCount < 24) {
            g_ui.ctrls[g_ui.ctrlCount++] = { id, { x, y, w, h } };
        }
    };

    add(kCtrlCloseX, 404, 11, 24, 24);
    for (int i = 0; i < kPresetCount; ++i) {
        int col = i % 4;
        int row = i / 4;
        add(kCtrlPreset0 + i, 24.0f + col * 99.0f, 68.0f + row * 32.0f, 92.0f, 26.0f);
    }
    add(kCtrlEditW, 74, 154, 86, 26);
    add(kCtrlEditH, 206, 154, 86, 26);
    add(kCtrlApplyCustom, 306, 154, 108, 26);
    add(kCtrlModeWindow, 24, 214, 190, 26);
    add(kCtrlModeBorder, 224, 214, 192, 26);
    add(kCtrlSharpCas, 24, 270, 126, 26);
    add(kCtrlSharpPoint, 157, 270, 126, 26);
    add(kCtrlSharpLinear, 290, 270, 126, 26);
    add(kCtrlChkAspect, 24, 306, 392, 20);
    add(kCtrlChkShowBtn, 24, 329, 392, 20);
    add(kCtrlChkHideGame, 24, 352, 392, 20);
    add(kCtrlBtnReset, 24, 384, 140, 28);
    add(kCtrlBtnClose, 326, 384, 90, 28);
}

int HitTestPanelControl(int clientX, int clientY) {
    if (!g_st.uiPanelOpen) return kCtrlNone;
    float lx = (static_cast<float>(clientX) - g_ui.panelX) / g_ui.panelScale;
    float ly = (static_cast<float>(clientY) - g_ui.panelY) / g_ui.panelScale;
    if (lx < 0.0f || ly < 0.0f || lx >= kPanelDesignW || ly >= kPanelDesignH) return kCtrlNone;
    for (int i = 0; i < g_ui.ctrlCount; ++i) {
        if (g_ui.ctrls[i].r.Contains(lx, ly)) return g_ui.ctrls[i].id;
    }
    return kCtrlNone;
}

bool PointInPanelBounds(int clientX, int clientY) {
    return clientX >= g_ui.panelX && clientX < g_ui.panelX + g_ui.panelW &&
           clientY >= g_ui.panelY && clientY < g_ui.panelY + g_ui.panelH;
}

void GetButtonClientRect(float& outX, float& outY, float& outW, float& outH) {
    int lx, ly, lw, lh;
    GetEffectiveButtonLogicalRect(lx, ly, lw, lh);
    float x0, y0, x1, y1;
    LogicalToClient(static_cast<float>(lx), static_cast<float>(ly), x0, y0);
    LogicalToClient(static_cast<float>(lx + lw), static_cast<float>(ly + lh), x1, y1);
    outX = floorf(x0 + 0.5f);
    outY = floorf(y0 + 0.5f);
    outW = floorf((x1 - x0) + 0.5f);
    outH = floorf((y1 - y0) + 0.5f);
    if (outW < 48.0f) outW = 48.0f;
    if (outH < 18.0f) outH = 18.0f;
}

bool PointInEmbeddedButton(int clientX, int clientY) {
    if (!IsButtonVisibleNow()) return false;
    float bx, by, bw, bh;
    GetButtonClientRect(bx, by, bw, bh);
    return clientX >= bx && clientX < bx + bw && clientY >= by && clientY < by + bh;
}

void EnsureButtonTexture(IDirect3DDevice9* dev, int physW, int physH) {
    const int stage = GetCurrentStageId();
    const bool compact = (stage != kStageLogin);
    const int state = g_st.btnDown ? 2 : (g_st.btnHover ? 1 : 0);
    const int key = (state << 2) | (compact ? 1 : 0);

    if (!g_ui.btnDirty && g_ui.btnTex && g_ui.btnTexW == physW && g_ui.btnTexH == physH && g_ui.btnStateKey == key) {
        return;
    }

    SoftCanvas c;
    if (!c.Create(physW, physH)) return;

    const float sc = static_cast<float>(physH) / (compact ? 22.0f : 28.0f);
    const float pad = 1.0f;
    c.DrawPopTagButton(pad, pad, static_cast<float>(physW) - pad * 2.0f,
                       static_cast<float>(physH) - pad * 2.0f - 1.2f * sc,
                       5.5f * sc, SoftCanvas::kThemeBlue, state == 1, state == 2, sc);

    const float dy = (state == 2) ? (0.8f * sc) : 0.0f;
    const float iconR = (compact ? 5.2f : 6.2f) * sc;
    const float iconCx = (compact ? 12.5f : 15.0f) * sc;
    const float iconCy = (static_cast<float>(physH) - 1.2f * sc) * 0.5f + dy;
    c.DrawGearIcon(iconCx, iconCy, iconR, { 255, 255, 255, 255 }, { 0, 44, 96, 230 });

    const wchar_t* label = compact ? L"设置" : L"显示设置";
    const int fontPx = ClampInt(static_cast<int>((compact ? 12.5f : 13.5f) * sc + 0.5f), 11, 44);
    const float textX = iconCx + iconR + 3.0f * sc;
    c.DrawTextAA(label, textX, dy, static_cast<float>(physW) - textX - 3.0f * sc,
                 static_cast<float>(physH) - 1.5f * sc, fontPx, true,
                 DT_CENTER | DT_VCENTER, { 255, 255, 255, 255 }, true, { 0, 38, 86, 235 });

    if (UploadCanvasToTexture(dev, c, g_ui.btnTex, g_ui.btnTexW, g_ui.btnTexH)) {
        g_ui.btnStateKey = key;
        g_ui.btnDirty = false;
    }
}

void DrawCheckbox(SoftCanvas& c, float sx, float sy, float sw, float sh, float sc,
                  bool checked, bool hover, const wchar_t* text)
{
    const float box = 14.0f * sc;
    const float bx = sx;
    const float by = sy + (sh - box) * 0.5f;

    ColorRGBA border = hover ? ColorRGBA{ 0x00, 0x70, 0xD8, 255 } : ColorRGBA{ 0x20, 0x78, 0xC8, 255 };
    ColorRGBA topC = checked ? ColorRGBA{ 0x0A, 0x8E, 0xE6, 255 } : ColorRGBA{ 0xFF, 0xFF, 0xFF, 255 };
    ColorRGBA botC = checked ? ColorRGBA{ 0x30, 0xC2, 0xFF, 255 } : ColorRGBA{ 0xE4, 0xF2, 0xFF, 255 };
    c.FillRoundedRectGrad(bx, by, box, box, 3.2f * sc, topC, botC, border, 1.3f * sc);

    if (checked) {
        const int fontPx = ClampInt(static_cast<int>(12.5f * sc + 0.5f), 10, 36);
        c.DrawTextAA(L"✓", bx - 1.0f, by - 1.0f, box + 2.0f, box + 2.0f, fontPx, true,
                     DT_CENTER | DT_VCENTER, { 255, 255, 255, 255 }, false);
    }

    const int fontPx = ClampInt(static_cast<int>(12.5f * sc + 0.5f), 11, 36);
    c.DrawTextAA(text, bx + box + 7.0f * sc, sy, sw - box - 7.0f * sc, sh, fontPx, false,
                 DT_LEFT | DT_VCENTER, { 0x16, 0x3A, 0x62, 255 }, false);
}

void EnsurePanelTexture(IDirect3DDevice9* dev) {
    ComputePanelLayout();
    const int pw = static_cast<int>(g_ui.panelW);
    const int ph = static_cast<int>(g_ui.panelH);
    const float sc = g_ui.panelScale;

    if (g_ui.focusEdit != kCtrlNone) {
        DWORD now = GetTickCount();
        if (now - g_ui.lastCaretTick >= 500) {
            g_ui.lastCaretTick = now;
            g_ui.caretVisible = !g_ui.caretVisible;
            g_ui.panelDirty = true;
        }
    }

    if (!g_ui.panelDirty && g_ui.panelTex && g_ui.panelTexW == pw && g_ui.panelTexH == ph) {
        return;
    }

    SoftCanvas c;
    if (!c.Create(pw, ph)) return;

    auto S = [sc](float v) { return v * sc; };

    c.FillRoundedRectGrad(
        S(2), S(2), S(kPanelDesignW - 4), S(kPanelDesignH - 4), S(14),
        { 0xFF, 0xCE, 0x26, 255 }, { 0xF5, 0x86, 0x08, 255 },
        { 0x52, 0x2B, 0x00, 255 }, S(2.0f));

    c.FillRoundedRectGrad(
        S(8), S(40), S(kPanelDesignW - 16), S(kPanelDesignH - 48), S(10),
        { 0xF2, 0xF9, 0xFF, 255 }, { 0xDF, 0xF1, 0xFF, 255 },
        { 0x0A, 0x6A, 0xBE, 255 }, S(1.6f));

    c.FillRoundedRectGrad(
        S(10), S(8), S(kPanelDesignW - 20), S(30), S(9),
        { 0x06, 0x84, 0xDC, 255 }, { 0x28, 0xB8, 0xFE, 255 },
        { 0x00, 0x3D, 0x7A, 255 }, S(1.4f));
    c.FillRoundedRectGrad(
        S(14), S(10), S(kPanelDesignW - 28), S(9), S(4.5f),
        { 0x7A, 0xEC, 0xFF, 210 }, { 0x7A, 0xEC, 0xFF, 20 },
        { 0, 0, 0, 0 }, 0.0f);

    c.DrawGearIcon(S(26), S(23), S(7.5f), { 255, 255, 255, 255 }, { 0, 48, 98, 230 });
    c.DrawTextAA(L"泡泡堂 · 显示与分辨率设置", S(38), S(9), S(350), S(28),
                 ClampInt(static_cast<int>(15.0f * sc + 0.5f), 12, 42), true,
                 DT_LEFT | DT_VCENTER, { 255, 255, 255, 255 }, true, { 0, 40, 88, 235 });

    c.DrawPopTagButton(S(404), S(11), S(24), S(24), S(6),
                       SoftCanvas::kThemeRed, g_ui.hoverCtrl == kCtrlCloseX, g_ui.downCtrl == kCtrlCloseX, sc);
    c.DrawTextAA(L"×", S(404), S(10), S(24), S(24),
                 ClampInt(static_cast<int>(17.0f * sc + 0.5f), 12, 42), true,
                 DT_CENTER | DT_VCENTER, { 255, 255, 255, 255 }, true, { 110, 18, 6, 220 });

    const int secFont    = ClampInt(static_cast<int>(12.0f * sc + 0.5f), 11, 34);
    const int btnFont    = ClampInt(static_cast<int>(12.0f * sc + 0.5f), 11, 34);
    const int presetFont = ClampInt(static_cast<int>(11.5f * sc + 0.5f), 10, 32);

    c.FillRoundedRectGrad(S(16), S(48), S(408), S(88), S(8),
                          { 255, 255, 255, 245 }, { 0xF4, 0xFA, 0xFF, 245 },
                          { 0x9C, 0xCF, 0xF5, 255 }, S(1.1f));
    c.DrawTextAA(L"快捷分辨率预设（点击立即切换）", S(24), S(50), S(300), S(17),
                 secFont, true, DT_LEFT | DT_VCENTER, { 0x0D, 0x58, 0xA6, 255 });

    for (int i = 0; i < kPresetCount; ++i) {
        const int id = kCtrlPreset0 + i;
        const int col = i % 4;
        const int row = i / 4;
        const bool active = (!g_cfg.borderless && g_cfg.width == kPresets[i].width && g_cfg.height == kPresets[i].height);
        c.DrawPopTagButton(
            S(24.0f + col * 99.0f), S(68.0f + row * 32.0f), S(92.0f), S(26.0f), S(6.0f),
            active ? SoftCanvas::kThemeOrange : SoftCanvas::kThemeBlue,
            g_ui.hoverCtrl == id, g_ui.downCtrl == id, sc);
        c.DrawTextAA(
            kPresets[i].label,
            S(24.0f + col * 99.0f), S(68.0f + row * 32.0f + (g_ui.downCtrl == id ? 0.8f : 0.0f)),
            S(92.0f), S(25.0f), presetFont, true, DT_CENTER | DT_VCENTER,
            { 255, 255, 255, 255 }, true,
            active ? ColorRGBA{ 120, 50, 0, 225 } : ColorRGBA{ 0, 38, 86, 225 });
    }

    c.FillRoundedRectGrad(S(16), S(142), S(408), S(46), S(8),
                          { 255, 255, 255, 245 }, { 0xF4, 0xFA, 0xFF, 245 },
                          { 0x9C, 0xCF, 0xF5, 255 }, S(1.1f));
    c.DrawTextAA(L"自定义:", S(24), S(154), S(50), S(26), btnFont, true,
                 DT_LEFT | DT_VCENTER, { 0x0D, 0x58, 0xA6, 255 });

    auto drawEdit = [&](int id, float ex, const wchar_t* val) {
        const bool focused = (g_ui.focusEdit == id);
        const bool hov = (g_ui.hoverCtrl == id);
        ColorRGBA bdr = focused ? ColorRGBA{ 0xFF, 0x8C, 0x00, 255 }
                                : (hov ? ColorRGBA{ 0x10, 0x88, 0xE8, 255 } : ColorRGBA{ 0x7A, 0xB8, 0xE8, 255 });
        c.FillRoundedRectGrad(S(ex), S(154), S(86), S(26), S(5),
                              { 255, 255, 255, 255 }, { 0xF6, 0xFB, 0xFF, 255 },
                              bdr, focused ? S(1.8f) : S(1.2f));
        wchar_t disp[12];
        if (focused && g_ui.caretVisible) swprintf(disp, 12, L"%s|", val);
        else swprintf(disp, 12, L"%s", val);
        c.DrawTextAA(disp, S(ex + 4), S(154), S(78), S(26), btnFont, true,
                     DT_CENTER | DT_VCENTER, { 0x10, 0x35, 0x5E, 255 });
    };
    drawEdit(kCtrlEditW, 74.0f, g_ui.editW);
    c.DrawTextAA(L"×", S(162), S(154), S(42), S(26), btnFont, true,
                 DT_CENTER | DT_VCENTER, { 0x16, 0x4A, 0x80, 255 });
    drawEdit(kCtrlEditH, 206.0f, g_ui.editH);

    c.DrawPopTagButton(S(306), S(154), S(108), S(26), S(6),
                       SoftCanvas::kThemeGreen,
                       g_ui.hoverCtrl == kCtrlApplyCustom, g_ui.downCtrl == kCtrlApplyCustom, sc);
    c.DrawTextAA(L"应用自定义", S(306), S(154 + (g_ui.downCtrl == kCtrlApplyCustom ? 0.8f : 0.0f)),
                 S(108), S(25), btnFont, true, DT_CENTER | DT_VCENTER,
                 { 255, 255, 255, 255 }, true, { 12, 82, 18, 225 });

    c.FillRoundedRectGrad(S(16), S(194), S(408), S(182), S(8),
                          { 255, 255, 255, 245 }, { 0xF4, 0xFA, 0xFF, 245 },
                          { 0x9C, 0xCF, 0xF5, 255 }, S(1.1f));

    c.DrawTextAA(L"显示模式（即时切换）", S(24), S(196), S(200), S(17),
                 secFont, true, DT_LEFT | DT_VCENTER, { 0x0D, 0x58, 0xA6, 255 });

    auto drawTogglePill = [&](int id, float px, float py, float pwD, const wchar_t* txt, bool active) {
        c.DrawPopTagButton(S(px), S(py), S(pwD), S(26), S(6),
                           active ? SoftCanvas::kThemeOrange : SoftCanvas::kThemeSoft,
                           g_ui.hoverCtrl == id, g_ui.downCtrl == id, sc);
        c.DrawTextAA(txt, S(px), S(py + (g_ui.downCtrl == id ? 0.8f : 0.0f)),
                     S(pwD), S(25), btnFont, active, DT_CENTER | DT_VCENTER,
                     active ? ColorRGBA{ 255, 255, 255, 255 } : ColorRGBA{ 0x16, 0x46, 0x7A, 255 },
                     active, { 120, 50, 0, 225 });
    };

    drawTogglePill(kCtrlModeWindow, 24, 214, 190, L"窗口模式（可拖边框）", g_cfg.borderless == 0);
    drawTogglePill(kCtrlModeBorder, 224, 214, 192, L"无边框全屏 (F11)", g_cfg.borderless != 0);

    c.DrawTextAA(L"画质精细度（2K / 高清防模糊）", S(24), S(250), S(260), S(17),
                 secFont, true, DT_LEFT | DT_VCENTER, { 0x0D, 0x58, 0xA6, 255 });

    drawTogglePill(kCtrlSharpCas, 24, 270, 126, L"超清锐化 (推荐)", g_cfg.sharpMode == kSharpCas);
    drawTogglePill(kCtrlSharpPoint, 157, 270, 126, L"像素点对点", g_cfg.sharpMode == kSharpPoint);
    drawTogglePill(kCtrlSharpLinear, 290, 270, 126, L"柔和双线性", g_cfg.sharpMode == kSharpLinear);

    DrawCheckbox(c, S(24), S(306), S(392), S(20), sc, g_cfg.keepAspect != 0,
                 g_ui.hoverCtrl == kCtrlChkAspect, L"保持 4:3 原生比例（黑边居中，不拉伸变形）");
    DrawCheckbox(c, S(24), S(329), S(392), S(20), sc, g_cfg.showBtn != 0,
                 g_ui.hoverCtrl == kCtrlChkShowBtn, L"大厅/房间右上角额外显示快捷按钮（平时在菜单->设置中）");
    DrawCheckbox(c, S(24), S(352), S(392), S(20), sc, g_cfg.hideBtnInGame != 0,
                 g_ui.hoverCtrl == kCtrlChkHideGame, L"游戏对局中自动隐藏快捷按钮（F10 随时呼出）");

    c.DrawPopTagButton(S(24), S(384), S(140), S(28), S(7),
                       SoftCanvas::kThemeBlue,
                       g_ui.hoverCtrl == kCtrlBtnReset, g_ui.downCtrl == kCtrlBtnReset, sc);
    c.DrawTextAA(L"恢复默认 800×600", S(24), S(384 + (g_ui.downCtrl == kCtrlBtnReset ? 0.8f : 0.0f)),
                 S(140), S(27), ClampInt(static_cast<int>(11.0f * sc + 0.5f), 10, 30), true, DT_CENTER | DT_VCENTER,
                 { 255, 255, 255, 255 }, true, { 0, 38, 86, 225 });

    c.DrawPopTagButton(S(326), S(384), S(90), S(28), S(7),
                       SoftCanvas::kThemeRed,
                       g_ui.hoverCtrl == kCtrlBtnClose, g_ui.downCtrl == kCtrlBtnClose, sc);
    c.DrawTextAA(L"关闭 (ESC)", S(326), S(384 + (g_ui.downCtrl == kCtrlBtnClose ? 0.8f : 0.0f)),
                 S(90), S(27), ClampInt(static_cast<int>(11.0f * sc + 0.5f), 10, 30), true, DT_CENTER | DT_VCENTER,
                 { 255, 255, 255, 255 }, true, { 110, 18, 6, 220 });

    wchar_t statusBuf[128];
    const float scaleX = static_cast<float>(g_vp.vpW) / static_cast<float>(kLogicalW);
    swprintf(statusBuf, 128, L"输出: %d×%d (%.2f×)", g_vp.clientW, g_vp.clientH, scaleX);
    c.DrawTextAA(statusBuf, S(168), S(385), S(154), S(26),
                 ClampInt(static_cast<int>(10.5f * sc + 0.5f), 10, 28), false,
                 DT_CENTER | DT_VCENTER, { 0x1C, 0x4E, 0x82, 255 });

    if (UploadCanvasToTexture(dev, c, g_ui.panelTex, g_ui.panelTexW, g_ui.panelTexH)) {
        g_ui.panelDirty = false;
    }
}

void EnsureCursorTexture(IDirect3DDevice9* dev, int sz) {
    if (g_ui.cursorTex && g_ui.cursorTexSize == sz) return;
    SoftCanvas c;
    if (!c.Create(sz, sz)) return;

    const float sc = static_cast<float>(sz) / 32.0f;
    const float vx[4] = { 2.0f * sc, 25.0f * sc, 13.5f * sc, 10.5f * sc };
    const float vy[4] = { 2.0f * sc, 14.5f * sc, 16.5f * sc, 26.5f * sc };

    auto edgeDist = [](float px, float py, float x0, float y0, float x1, float y1) {
        float ex = x1 - x0, ey = y1 - y0;
        float len2 = ex * ex + ey * ey;
        float t = len2 > 0.0f ? ((px - x0) * ex + (py - y0) * ey) / len2 : 0.0f;
        if (t < 0.0f) t = 0.0f;
        if (t > 1.0f) t = 1.0f;
        float dx = px - (x0 + ex * t);
        float dy = py - (y0 + ey * t);
        return sqrtf(dx * dx + dy * dy);
    };

    auto inTri = [](float px, float py, float ax, float ay, float bx, float by, float cx, float cy) {
        float d1 = (px - bx) * (ay - by) - (ax - bx) * (py - by);
        float d2 = (px - cx) * (by - cy) - (bx - cx) * (py - cy);
        float d3 = (px - ax) * (cy - ay) - (cx - ax) * (py - ay);
        bool neg = (d1 < 0) || (d2 < 0) || (d3 < 0);
        bool pos = (d1 > 0) || (d2 > 0) || (d3 > 0);
        return !(neg && pos);
    };

    for (int py = 0; py < sz; ++py) {
        for (int px = 0; px < sz; ++px) {
            float fx = static_cast<float>(px) + 0.5f;
            float fy = static_cast<float>(py) + 0.5f;
            bool inside = inTri(fx, fy, vx[0], vy[0], vx[1], vy[1], vx[2], vy[2]) ||
                          inTri(fx, fy, vx[0], vy[0], vx[2], vy[2], vx[3], vy[3]);
            float minD = 999.0f;
            for (int k = 0; k < 4; ++k) {
                int nk = (k + 1) % 4;
                float d = edgeDist(fx, fy, vx[k], vy[k], vx[nk], vy[nk]);
                if (d < minD) minD = d;
            }
            float sdf = inside ? -minD : minD;
            if (sdf > 3.2f * sc) continue;

            if (sdf < 2.1f * sc) {
                float a = ClampInt(static_cast<int>((2.1f * sc - sdf) * 255.0f), 0, 255) / 255.0f;
                c.BlendPixel(px, py, 0x00, 0x32, 0x6E, static_cast<uint8_t>(a * 245.0f));
            }
            if (sdf < 1.25f * sc) {
                float a = ClampInt(static_cast<int>((1.25f * sc - sdf) * 255.0f), 0, 255) / 255.0f;
                c.BlendPixel(px, py, 255, 255, 255, static_cast<uint8_t>(a * 255.0f));
            }
            if (sdf < -0.6f * sc) {
                float a = ClampInt(static_cast<int>((-0.6f * sc - sdf) * 255.0f), 0, 255) / 255.0f;
                float t = fy / (26.0f * sc);
                if (t < 0.0f) t = 0.0f;
                if (t > 1.0f) t = 1.0f;
                c.BlendPixel(px, py,
                             LerpU8(0x52, 0x08, t), LerpU8(0xEC, 0x9C, t), LerpU8(0xFF, 0xF5, t),
                             static_cast<uint8_t>(a * 255.0f));
            }
        }
    }

    int tw = 0, th = 0;
    if (UploadCanvasToTexture(dev, c, g_ui.cursorTex, tw, th)) {
        g_ui.cursorTexSize = sz;
    }
}

bool HandleEditKeyMessage(UINT msg, WPARAM wp) {
    if (g_ui.focusEdit == kCtrlNone) return false;
    if (msg == WM_KEYDOWN) {
        if (wp == VK_RETURN) {
            ApplyCustomResolutionFromEdits();
            g_ui.focusEdit = kCtrlNone;
            return true;
        }
        if (wp == VK_TAB) {
            g_ui.focusEdit = (g_ui.focusEdit == kCtrlEditW) ? kCtrlEditH : kCtrlEditW;
            g_ui.lastCaretTick = GetTickCount();
            g_ui.caretVisible = true;
            g_ui.panelDirty = true;
            g_ui.optPageDirty = true;
            return true;
        }
        if (wp == VK_BACK) {
            wchar_t* buf = (g_ui.focusEdit == kCtrlEditW) ? g_ui.editW : g_ui.editH;
            size_t len = wcslen(buf);
            if (len > 0) {
                buf[len - 1] = L'\0';
                g_ui.panelDirty = true;
                g_ui.optPageDirty = true;
            }
            return true;
        }
        if (wp == VK_DELETE) {
            wchar_t* buf = (g_ui.focusEdit == kCtrlEditW) ? g_ui.editW : g_ui.editH;
            if (buf[0] != L'\0') {
                buf[0] = L'\0';
                g_ui.panelDirty = true;
                g_ui.optPageDirty = true;
            }
            return true;
        }
        if (wp != VK_ESCAPE) {
            return true;
        }
    }
    if (msg == WM_CHAR) {
        if (wp >= L'0' && wp <= L'9') {
            wchar_t* buf = (g_ui.focusEdit == kCtrlEditW) ? g_ui.editW : g_ui.editH;
            size_t len = wcslen(buf);
            if (len < 4) {
                buf[len] = static_cast<wchar_t>(wp);
                buf[len + 1] = L'\0';
                g_ui.panelDirty = true;
                g_ui.optPageDirty = true;
            }
        }
        return true;
    }
    return false;
}

} // namespace

void UI_ReleaseResources() {
    SafeReleaseTex(g_ui.btnTex);
    SafeReleaseTex(g_ui.panelTex);
    SafeReleaseTex(g_ui.optTabTex);
    SafeReleaseTex(g_ui.optPageTex);
    SafeReleaseTex(g_ui.cursorTex);
    g_ui.btnTexW = g_ui.btnTexH = 0;
    g_ui.panelTexW = g_ui.panelTexH = 0;
    g_ui.optTabTexW = g_ui.optTabTexH = 0;
    g_ui.optPageTexW = g_ui.optPageTexH = 0;
    g_ui.cursorTexSize = 0;
    g_ui.btnDirty = true;
    g_ui.panelDirty = true;
    g_ui.optPageDirty = true;
    g_ui.optTabHoverKey = -1;
}

void UI_InvalidatePanelTexture() {
    g_ui.panelDirty = true;
    g_ui.optPageDirty = true;
}

void UI_InvalidateButtonTexture() {
    g_ui.btnDirty = true;
}

void UI_SyncEditBuffersFromConfig() {
    SyncEditBuffersFromConfig();
    g_ui.panelDirty = true;
    g_ui.optPageDirty = true;
}

void UI_OpenPanel() {
    SyncEditBuffersFromConfig();
    // If native COptionDialog is already open (and topmost), jump directly to our embedded 3rd tab!
    if (g_st.optDlgVisible && IsOptionDialogTopmost()) {
        g_st.optTabActive = true;
        g_st.uiPanelOpen = false;
        g_ui.optPageDirty = true;
        ComputeOptionPageLayout();
        if (PointInOptionPageContent(g_st.curMouseClientX, g_st.curMouseClientY)) {
            ParkGameCursorOffscreen();
        }
        return;
    }
    g_st.uiPanelOpen = true;
    g_ui.hoverCtrl = kCtrlNone;
    g_ui.downCtrl = kCtrlNone;
    g_ui.focusEdit = kCtrlNone;
    g_ui.panelDirty = true;
    ComputePanelLayout();
    // P1-2: Immediately park CA.exe's cached CCursor off-screen even when opened via keyboard F10!
    ParkGameCursorOffscreen();
}

void UI_ClosePanel() {
    g_st.uiPanelOpen = false;
    g_ui.hoverCtrl = kCtrlNone;
    g_ui.downCtrl = kCtrlNone;
    g_ui.focusEdit = kCtrlNone;
    // Restore CA.exe's cursor to current pointer position cleanly on close
    if (g_st.mouseInWindow) {
        SyncGameCursorToClient(g_st.curMouseClientX, g_st.curMouseClientY);
    }
}

void UI_TogglePanel() {
    if (g_st.optDlgVisible && g_st.optTabActive) {
        g_st.optTabActive = false;
        g_ui.focusEdit = kCtrlNone;
        return;
    }
    if (g_st.uiPanelOpen) UI_ClosePanel();
    else UI_OpenPanel();
}

void UI_OnFrameEndSyncOptionDialog() {
    // COptionDialog::Render sets optDlgLastFrame = frameCounter every frame while open.
    bool visibleThisFrame = (g_st.optDlgLastFrame == g_st.frameCounter && g_st.optDlgPtr != nullptr);
    if (!visibleThisFrame && g_st.optDlgVisible) {
        g_st.optDlgVisible = false;
        g_st.optTabActive = false;
        g_ui.optTab2Hover = false;
        g_ui.focusEdit = kCtrlNone;
        g_ui.hoverCtrl = kCtrlNone;
        g_ui.downCtrl = kCtrlNone;
    } else {
        g_st.optDlgVisible = visibleThisFrame;
    }
}

bool UI_ShouldSuppressGameCursor() {
    if (g_st.uiPanelOpen || g_st.btnHover || g_st.btnDown || g_st.btnDragging) return true;
    if (g_st.optDlgVisible && IsOptionDialogTopmost()) {
        if (!g_st.optTabActive && g_ui.optTab2Hover) return true;
        if (g_st.optTabActive && PointInOptionPageContent(g_st.curMouseClientX, g_st.curMouseClientY)) return true;
    }
    return false;
}

bool UI_HandleWindowMessage(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp, LRESULT* outResult) {
    if (msg == WM_CAPTURECHANGED) {
        g_st.btnDown = false;
        g_st.btnDragging = false;
        g_ui.downCtrl = kCtrlNone;
        g_ui.btnDirty = true;
        g_ui.panelDirty = true;
        g_ui.optPageDirty = true;
        return false;
    }

    if (msg == WM_MOUSELEAVE) {
        g_st.mouseInWindow = false;
        g_st.hoverTrackActive = false;
        if (g_st.btnHover) { g_st.btnHover = false; g_ui.btnDirty = true; }
        if (g_ui.optTab2Hover) { g_ui.optTab2Hover = false; }
        if (g_ui.hoverCtrl != kCtrlNone) {
            g_ui.hoverCtrl = kCtrlNone;
            g_ui.panelDirty = true;
            g_ui.optPageDirty = true;
        }
        return false;
    }

    if (msg >= WM_MOUSEFIRST && msg <= WM_MOUSELAST && msg != WM_MOUSEWHEEL) {
        g_st.curMouseClientX = GET_X_LPARAM(lp);
        g_st.curMouseClientY = GET_Y_LPARAM(lp);
        g_st.mouseInWindow = true;
        if (!g_st.hoverTrackActive) {
            g_st.hoverTrackActive = true;
            TRACKMOUSEEVENT tme = { sizeof(tme), TME_LEAVE, hwnd, 0 };
            TrackMouseEvent(&tme);
        }
    }

    // =========================================================================
    // 1. Standalone PopTag Panel (LoginStage button / F10)
    // =========================================================================
    if (g_st.uiPanelOpen) {
        ComputePanelLayout();

        if (msg == WM_KEYDOWN && wp == VK_ESCAPE) {
            UI_ClosePanel();
            if (outResult) *outResult = 0;
            return true;
        }
        if (HandleEditKeyMessage(msg, wp)) {
            if (outResult) *outResult = 0;
            return true;
        }

        if (msg == WM_MOUSEMOVE) {
            int hit = HitTestPanelControl(g_st.curMouseClientX, g_st.curMouseClientY);
            if (hit != g_ui.hoverCtrl) {
                g_ui.hoverCtrl = hit;
                g_ui.panelDirty = true;
            }
            if (outResult) *outResult = 0;
            return true;
        }

        if (msg == WM_LBUTTONDOWN || msg == WM_LBUTTONDBLCLK) {
            if (!PointInPanelBounds(g_st.curMouseClientX, g_st.curMouseClientY)) {
                UI_ClosePanel();
                if (outResult) *outResult = 0;
                return true;
            }
            int hit = HitTestPanelControl(g_st.curMouseClientX, g_st.curMouseClientY);
            g_ui.downCtrl = hit;
            if (hit != kCtrlEditW && hit != kCtrlEditH && g_ui.focusEdit != kCtrlNone) {
                g_ui.focusEdit = kCtrlNone;
            }
            g_ui.panelDirty = true;
            SetCapture(hwnd);
            if (outResult) *outResult = 0;
            return true;
        }

        if (msg == WM_LBUTTONUP) {
            int hit = HitTestPanelControl(g_st.curMouseClientX, g_st.curMouseClientY);
            int pressed = g_ui.downCtrl;
            g_ui.downCtrl = kCtrlNone;
            if (GetCapture() == hwnd) ReleaseCapture();
            g_ui.panelDirty = true;
            if (pressed != kCtrlNone && pressed == hit) {
                ActivateControl(pressed);
            }
            if (outResult) *outResult = 0;
            return true;
        }

        if (msg == WM_RBUTTONDOWN || msg == WM_RBUTTONUP || msg == WM_MOUSEWHEEL) {
            if (outResult) *outResult = 0;
            return true;
        }
        return false;
    }

    // =========================================================================
    // 2. Native COptionDialog 3rd Tab ("菜单 -> 设置 -> 画面设置")
    // P0-2: Only intercept input when COptionDialog is the topmost modal dialog
    // (never steal clicks from SoftKey / BlockList / confirm popups above it!)
    // =========================================================================
    if (g_st.optDlgVisible && !IsOptionDialogTopmost()) {
        g_ui.optTab2Hover = false;
    } else if (g_st.optDlgVisible) {
        if (!g_st.optTabActive) {
            // Only intercept hover/click on our 3rd tab header ("画面设置")
            if (msg == WM_MOUSEMOVE) {
                bool over = PointInOptionTab2(g_st.curMouseClientX, g_st.curMouseClientY);
                g_ui.optTab2Hover = over;
                if (over) {
                    if (outResult) *outResult = 0;
                    return true;
                }
                return false;
            }
            if (msg == WM_LBUTTONDOWN || msg == WM_LBUTTONDBLCLK) {
                if (PointInOptionTab2(g_st.curMouseClientX, g_st.curMouseClientY)) {
                    g_st.optTabActive = true;
                    g_ui.optTab2Hover = false;
                    g_ui.hoverCtrl = kCtrlOptTab2;
                    g_ui.downCtrl = kCtrlNone;
                    g_ui.focusEdit = kCtrlNone;
                    SyncEditBuffersFromConfig();
                    g_ui.optPageDirty = true;
                    ComputeOptionPageLayout();
                    if (outResult) *outResult = 0;
                    return true;
                }
                return false;
            }
        } else {
            // 3rd tab ("画面设置") is active inside native COptionDialog!
            ComputeOptionPageLayout();

            if (HandleEditKeyMessage(msg, wp)) {
                if (outResult) *outResult = 0;
                return true;
            }

            if (msg == WM_MOUSEMOVE) {
                bool inPage = PointInOptionPageContent(g_st.curMouseClientX, g_st.curMouseClientY);
                int hit = inPage ? HitTestOptionPageControl(g_st.curMouseClientX, g_st.curMouseClientY) : kCtrlNone;
                if (hit != g_ui.hoverCtrl) {
                    g_ui.hoverCtrl = hit;
                    g_ui.optPageDirty = true;
                }
                if (inPage) {
                    if (outResult) *outResult = 0;
                    return true;
                }
                // Outside our tab content (e.g. BGM/SFX sliders, title bar drag, OK/Cancel): pass to CA.exe!
                return false;
            }

            if (msg == WM_LBUTTONDOWN || msg == WM_LBUTTONDBLCLK) {
                if (!PointInOptionPageContent(g_st.curMouseClientX, g_st.curMouseClientY)) {
                    // Clicking native OK/Cancel or BGM/SFX sliders: commit pending edit focus cleanly & pass through
                    if (g_ui.focusEdit != kCtrlNone) {
                        g_ui.focusEdit = kCtrlNone;
                        g_ui.optPageDirty = true;
                    }
                    return false;
                }

                int hit = HitTestOptionPageControl(g_st.curMouseClientX, g_st.curMouseClientY);
                // Clicking "综合" (Tab 0) or "游戏道具" (Tab 1): close our 3rd tab, sync cursor, & pass click to CA.exe!
                if (hit == kCtrlOptTab0 || hit == kCtrlOptTab1) {
                    g_st.optTabActive = false;
                    g_ui.focusEdit = kCtrlNone;
                    g_ui.hoverCtrl = kCtrlNone;
                    g_ui.downCtrl = kCtrlNone;
                    // P1-2: Sync CA.exe cursor from (-100,-100) to the real tab position before forwarding click!
                    SyncGameCursorToClient(g_st.curMouseClientX, g_st.curMouseClientY);
                    return false;
                }

                g_ui.downCtrl = hit;
                if (hit != kCtrlEditW && hit != kCtrlEditH && g_ui.focusEdit != kCtrlNone) {
                    g_ui.focusEdit = kCtrlNone;
                }
                g_ui.optPageDirty = true;
                SetCapture(hwnd);
                if (outResult) *outResult = 0;
                return true;
            }

            if (msg == WM_LBUTTONUP) {
                if (g_ui.downCtrl != kCtrlNone || PointInOptionPageContent(g_st.curMouseClientX, g_st.curMouseClientY)) {
                    int hit = HitTestOptionPageControl(g_st.curMouseClientX, g_st.curMouseClientY);
                    int pressed = g_ui.downCtrl;
                    g_ui.downCtrl = kCtrlNone;
                    if (GetCapture() == hwnd) ReleaseCapture();
                    g_ui.optPageDirty = true;
                    if (pressed != kCtrlNone && pressed == hit && pressed != kCtrlOptTab2) {
                        ActivateControl(pressed);
                    }
                    if (outResult) *outResult = 0;
                    return true;
                }
                return false;
            }

            if ((msg == WM_RBUTTONDOWN || msg == WM_RBUTTONUP || msg == WM_MOUSEWHEEL) &&
                PointInOptionPageContent(g_st.curMouseClientX, g_st.curMouseClientY))
            {
                if (outResult) *outResult = 0;
                return true;
            }
        }
    }

    // =========================================================================
    // 3. Embedded Button (LoginStage bottom-right / optional Lobby top-right)
    // =========================================================================
    if (!IsButtonVisibleNow()) {
        if (g_st.btnHover || g_st.btnDown || g_st.btnDragging) {
            g_st.btnHover = g_st.btnDown = g_st.btnDragging = false;
            g_ui.btnDirty = true;
        }
        return false;
    }

    if (msg == WM_MOUSEMOVE) {
        if (g_st.btnDragging) {
            POINT pt = {};
            GetCursorPos(&pt);
            if (g_vp.vpW > 0 && g_vp.vpH > 0) {
                int lx, ly, lw, lh;
                GetEffectiveButtonLogicalRect(lx, ly, lw, lh);
                int dx = MulDiv(pt.x - g_st.dragStartScreen.x, kLogicalW, g_vp.vpW);
                int dy = MulDiv(pt.y - g_st.dragStartScreen.y, kLogicalH, g_vp.vpH);
                g_cfg.customBtnPos = 1;
                g_cfg.btnX = ClampInt(g_st.dragStartBtnX + dx, 0, kLogicalW - lw);
                g_cfg.btnY = ClampInt(g_st.dragStartBtnY + dy, 0, kLogicalH - lh);
            }
            if (outResult) *outResult = 0;
            return true;
        }
        bool over = PointInEmbeddedButton(g_st.curMouseClientX, g_st.curMouseClientY);
        if (over != g_st.btnHover) {
            g_st.btnHover = over;
            g_ui.btnDirty = true;
        }
        if (over) {
            if (outResult) *outResult = 0;
            return true;
        }
        return false;
    }

    if (msg == WM_LBUTTONDOWN || msg == WM_LBUTTONDBLCLK) {
        if (PointInEmbeddedButton(g_st.curMouseClientX, g_st.curMouseClientY)) {
            g_st.btnDown = true;
            g_st.btnHover = true;
            g_ui.btnDirty = true;
            SetCapture(hwnd);
            if (outResult) *outResult = 0;
            return true;
        }
        return false;
    }

    if (msg == WM_LBUTTONUP) {
        if (g_st.btnDown) {
            g_st.btnDown = false;
            g_ui.btnDirty = true;
            if (GetCapture() == hwnd) ReleaseCapture();
            if (PointInEmbeddedButton(g_st.curMouseClientX, g_st.curMouseClientY)) {
                UI_OpenPanel();
            }
            if (outResult) *outResult = 0;
            return true;
        }
        return false;
    }

    if (msg == WM_RBUTTONDOWN) {
        if (PointInEmbeddedButton(g_st.curMouseClientX, g_st.curMouseClientY)) {
            int lx, ly, lw, lh;
            GetEffectiveButtonLogicalRect(lx, ly, lw, lh);
            g_st.btnDragging = true;
            GetCursorPos(&g_st.dragStartScreen);
            g_st.dragStartBtnX = lx;
            g_st.dragStartBtnY = ly;
            SetCapture(hwnd);
            if (outResult) *outResult = 0;
            return true;
        }
        return false;
    }

    if (msg == WM_RBUTTONUP) {
        if (g_st.btnDragging) {
            g_st.btnDragging = false;
            if (GetCapture() == hwnd) ReleaseCapture();
            SaveConfig();
            if (outResult) *outResult = 0;
            return true;
        }
        return false;
    }

    return false;
}

void UI_RenderOptionDialogInGameRT(IDirect3DDevice9* dev) {
    if (!dev || !g_st.optDlgVisible || g_st.uiPanelOpen) return;

    if (!g_st.optTabActive) {
        int lx, ly, lw, lh;
        GetOptionTab2LogicalRect(lx, ly, lw, lh);
        EnsureOptionInactiveTabTexture(dev);
        if (g_ui.optTabTex) {
            DrawTexturedQuad(dev, g_ui.optTabTex,
                             static_cast<float>(lx), static_cast<float>(ly),
                             static_cast<float>(lw), static_cast<float>(lh));
        }
    } else {
        float dl, dt, dw, dh;
        GetOptionDialogLogicalBounds(dl, dt, dw, dh);
        EnsureOptionActivePageTexture(dev);
        if (g_ui.optPageTex) {
            DrawTexturedQuad(dev, g_ui.optPageTex,
                             dl + static_cast<float>(kOptBoxRelL),
                             dt + static_cast<float>(kOptBoxRelT),
                             static_cast<float>(kOptBoxW),
                             static_cast<float>(kOptBoxH));
        }
    }
}

void UI_RenderOverlay(IDirect3DDevice9* dev) {
    if (!dev) return;

    // P1-3: Hide BackBuffer embedded button during D3D9 fade-out / fade-in scene transitions
    // so it never floats bright on top of a darkened fade screen!
    const bool inFadeTransition = g_st.inFadeScene ||
        (g_st.isCaExe && *reinterpret_cast<const int*>(0x009905E8) < 250);

    // 1. Embedded button (LoginStage bottom-right, or optional Lobby top-right)
    if (!inFadeTransition && IsButtonVisibleNow()) {
        float bx, by, bw, bh;
        GetButtonClientRect(bx, by, bw, bh);
        EnsureButtonTexture(dev, static_cast<int>(bw), static_cast<int>(bh));
        if (g_ui.btnTex) {
            DrawTexturedQuad(dev, g_ui.btnTex, bx, by, bw, bh);
        }
    }

    // 2. Standalone PopTag Settings Panel (LoginStage / F10)
    if (g_st.uiPanelOpen) {
        DrawSolidRect(dev, 0.0f, 0.0f,
                      static_cast<float>(g_vp.clientW), static_cast<float>(g_vp.clientH),
                      D3DCOLOR_ARGB(110, 6, 22, 48));
        EnsurePanelTexture(dev);
        if (g_ui.panelTex) {
            DrawTexturedQuad(dev, g_ui.panelTex, g_ui.panelX, g_ui.panelY, g_ui.panelW, g_ui.panelH);
        }
    }

    // 3. Crisp top-layer PopTag cartoon cursor when hovering our UI
    if (UI_ShouldSuppressGameCursor() && g_st.mouseInWindow) {
        float curScale = static_cast<float>(g_vp.vpH) / static_cast<float>(kLogicalH);
        if (curScale < 1.0f) curScale = 1.0f;
        if (curScale > 2.5f) curScale = 2.5f;
        int curSz = ClampInt(static_cast<int>(30.0f * curScale + 0.5f), 28, 76);
        EnsureCursorTexture(dev, curSz);
        if (g_ui.cursorTex) {
            float hot = 2.0f * (static_cast<float>(curSz) / 32.0f);
            DrawTexturedQuad(dev, g_ui.cursorTex,
                             static_cast<float>(g_st.curMouseClientX) - hot,
                             static_cast<float>(g_st.curMouseClientY) - hot,
                             static_cast<float>(curSz), static_cast<float>(curSz));
        }
    }
}

} // namespace poptag
