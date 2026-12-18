#include "DisplaySettings.h"
#include <stdio.h>
#include <string.h>

namespace poptag {

DisplayConfig g_cfg;
ViewportState g_vp;
RuntimeState  g_st;

namespace {

constexpr uintptr_t kAddrMainGamePtr       = 0x00993CCC;
constexpr uintptr_t kAddrIsFullscreen      = 0x00A48CAC;
constexpr uintptr_t kAddrOptionDlgVtblSlot = 0x00895A5C; // COptionDialog::Render (0x00489606)
constexpr uintptr_t kAddrOptionDlgRender   = 0x00489606;

using OptionRenderFn = void(__thiscall*)(void*, void*);
OptionRenderFn g_origOptionDlgRender = nullptr;

// __fastcall (ecx=this, edx=ignored, [esp+4]=pRenderer, ret 4) matches MSVC __thiscall(void*)
static void __fastcall Hook_OptionDialog_Render(void* self, void*, void* pRenderer) {
    if (self) {
        // CDialog +0x30 stores (x, y, width, height) in logical 800x600 coordinates
        const int* xywh = reinterpret_cast<const int*>(reinterpret_cast<const char*>(self) + 0x30);
        g_st.optDlgPtr = self;
        g_st.optDlgRect.left   = xywh[0];
        g_st.optDlgRect.top    = xywh[1];
        g_st.optDlgRect.right  = xywh[0] + xywh[2];
        g_st.optDlgRect.bottom = xywh[1] + xywh[3];
        g_st.optDlgCurTab      = *reinterpret_cast<const int*>(reinterpret_cast<const char*>(self) + 0x49FC);
        g_st.optDlgLastFrame = g_st.frameCounter;
        g_st.optDlgVisible = true;
    }
    if (g_origOptionDlgRender) {
        g_origOptionDlgRender(self, pRenderer);
    }
    // P0-2: Render our embedded 3rd tab/page immediately after native COptionDialog::Render
    // so it inherits exact native Z-order (always underneath SoftKey / BlockList / CCursor!).
    D3D_RenderOptionDialogHooked();
}

void EnforceCleanWindowTitle(HWND hwnd) {
    if (!hwnd) return;
    DefWindowProcW(hwnd, WM_SETTEXT, 0, reinterpret_cast<LPARAM>(L"泡泡堂"));
}

// Original SetWindowLongW imported by CharacterSelect.dll
using SetWindowLongWFn = LONG(WINAPI*)(HWND, int, LONG);
SetWindowLongWFn g_charSelOrigSetWindowLongW = nullptr;

using SetProcessDpiAwarenessContextFn = BOOL(WINAPI*)(HANDLE);
using SetProcessDPIAwareFn            = BOOL(WINAPI*)();
using GetDpiForWindowFn               = UINT(WINAPI*)(HWND);

HBRUSH g_hBrushBlack = nullptr;

void EnableDpiAwarenessSafe() {
    HMODULE u32 = GetModuleHandleA("USER32.dll");
    if (u32) {
        auto fnCtx = reinterpret_cast<SetProcessDpiAwarenessContextFn>(
            GetProcAddress(u32, "SetProcessDpiAwarenessContext"));
        if (fnCtx && fnCtx(reinterpret_cast<HANDLE>(static_cast<intptr_t>(-4)))) {
            g_st.dpi = 96;
            return;
        }
        auto fnAware = reinterpret_cast<SetProcessDPIAwareFn>(
            GetProcAddress(u32, "SetProcessDPIAware"));
        if (fnAware) {
            fnAware();
        }
    }
    g_st.dpi = 96;
}

void UpdateDpi(HWND hwnd) {
    if (!hwnd) hwnd = g_st.hwndMain;
    int dpi = 96;
    if (hwnd) {
        HMODULE u32 = GetModuleHandleA("USER32.dll");
        if (u32) {
            auto fn = reinterpret_cast<GetDpiForWindowFn>(GetProcAddress(u32, "GetDpiForWindow"));
            if (fn) {
                UINT d = fn(hwnd);
                if (d >= 96) dpi = static_cast<int>(d);
            }
        }
    }
    if (dpi == 96) {
        HDC dc = GetDC(nullptr);
        if (dc) {
            int d = GetDeviceCaps(dc, LOGPIXELSX);
            if (d > 0) dpi = d;
            ReleaseDC(nullptr, dc);
        }
    }
    g_st.dpi = ClampInt(dpi, 96, 384);
}

void EnsureIniPath() {
    if (g_st.iniReady) return;
    DWORD len = GetModuleFileNameW(g_st.hInst, g_st.iniPath, MAX_PATH);
    if (len == 0 || len >= MAX_PATH) {
        wcscpy(g_st.iniPath, L"display.ini");
        g_st.iniReady = true;
        return;
    }
    wchar_t* slash = wcsrchr(g_st.iniPath, L'\\');
    if (slash) {
        wcscpy(slash + 1, L"display.ini");
    } else {
        wcscpy(g_st.iniPath, L"display.ini");
    }
    g_st.iniReady = true;
}

void WriteIniInt(const wchar_t* key, int value) {
    wchar_t buf[32];
    swprintf(buf, 32, L"%d", value);
    WritePrivateProfileStringW(L"Display", key, buf, g_st.iniPath);
}

bool PatchBytes(uintptr_t va, const void* bytes, size_t size) {
    DWORD oldProt = 0;
    if (!VirtualProtect(reinterpret_cast<void*>(va), size, PAGE_EXECUTE_READWRITE, &oldProt)) {
        return false;
    }
    memcpy(reinterpret_cast<void*>(va), bytes, size);
    FlushInstructionCache(GetCurrentProcess(), reinterpret_cast<void*>(va), size);
    DWORD dummy = 0;
    VirtualProtect(reinterpret_cast<void*>(va), size, oldProt, &dummy);
    return true;
}

bool PatchRel32(uintptr_t va, uint8_t opcode, const void* target, size_t nopCount) {
    uint8_t buf[32];
    if (5 + nopCount > sizeof(buf)) return false;
    int32_t rel = static_cast<int32_t>(
        reinterpret_cast<uintptr_t>(target) - (va + 5));
    buf[0] = opcode;
    memcpy(buf + 1, &rel, 4);
    for (size_t i = 0; i < nopCount; ++i) {
        buf[5 + i] = 0x90;
    }
    return PatchBytes(va, buf, 5 + nopCount);
}

// =============================================================================
// Naked / Exact-Convention Trampolines for CA.exe Inline Hooks
// =============================================================================

static void __stdcall ForceWindowedImpl() {
    *reinterpret_cast<DWORD*>(kAddrIsFullscreen) = 0;
}

__attribute__((naked)) void Trampoline_ForceWindowed() {
    __asm__ volatile (
        "pusha\n\t"
        "call %P0\n\t"
        "popa\n\t"
        "ret\n\t"
        : : "i"(ForceWindowedImpl)
    );
}

static int __stdcall ToggleFullscreenImpl() {
    ToggleBorderlessFullscreen();
    return 1;
}

__attribute__((naked)) void Trampoline_ToggleFullscreen() {
    __asm__ volatile (
        "call %P0\n\t"
        "ret\n\t"
        : : "i"(ToggleFullscreenImpl)
    );
}

// Replaces 7 bytes at 0x0077FF10: `mov eax, [0xA48E34]; test eax, eax`
// Must preserve ecx (D3D9Renderer*) and leave ZF set according to eax!
__attribute__((naked)) void Trampoline_PreBeginScene() {
    __asm__ volatile (
        "push %%ecx\n\t"
        "call %P0\n\t"      // __fastcall: ecx = renderer -> eax = pDev or nullptr
        "pop %%ecx\n\t"
        "test %%eax, %%eax\n\t"
        "ret\n\t"
        : : "i"(Hook_PreBeginScene)
    );
}

// Replaces 7 bytes at 0x0078009E: `push 1; push 0x1B; push eax; call edx`
__attribute__((naked)) void Trampoline_AfterBeginScene() {
    __asm__ volatile (
        "push $1\n\t"
        "push $0x1B\n\t"
        "push %%eax\n\t"
        "call *%%edx\n\t"
        "call %P0\n\t"
        "ret\n\t"
        : : "i"(Hook_AfterBeginScene)
    );
}

// Replaces 11 bytes at 0x00781417: `mov ecx, [eax]; mov edx, [ecx+0xA4]; push eax; call edx`
// Input: eax = pDev; Output: eax = HRESULT
__attribute__((naked)) void Trampoline_FadeBeginScene() {
    __asm__ volatile (
        "push %%eax\n\t"
        "call %P0\n\t"
        "ret\n\t"
        : : "i"(Hook_FadeBeginScene)
    );
}

// Replaces EndScene call at 0x00780109 (11B) and 0x00781448 (16B)
static void __stdcall CompositeAndEndSceneEntry() {
    D3D_CompositeAndEndScene();
}

// Replaces 11 bytes at 0x0077E727: `push 0; push 0; push 0; push 0; push eax; call edx`
// Input: eax = pDev; Output: eax = HRESULT
__attribute__((naked)) void Trampoline_Present() {
    __asm__ volatile (
        "push %%eax\n\t"
        "call %P0\n\t"
        "ret\n\t"
        : : "i"(Hook_Present)
    );
}

// =============================================================================
// Bink Intro Video (nm.bik / NEXON LOGO) High-DPI 4:3 Centered Scaling Hooks
// =============================================================================
constexpr uintptr_t kIatBinkBufferBlit    = 0x00889648;
constexpr uintptr_t kIatBinkBufferClose   = 0x00889658;
constexpr uintptr_t kIatBinkCopyToBuffer  = 0x00889660;

using BinkCopyToBufferFn = int(WINAPI*)(void*, void*, int, uint32_t, uint32_t, uint32_t, uint32_t);
using BinkBufferBlitFn   = void(WINAPI*)(void*, void*, uint32_t);
using BinkBufferCloseFn  = void(WINAPI*)(void*);

HDC     g_binkDc   = nullptr;
HBITMAP g_binkBmp  = nullptr;
HBITMAP g_binkOld  = nullptr;
void*   g_binkBits = nullptr;
int     g_binkW    = 0;
int     g_binkH    = 0;

void DestroyBinkCanvas() {
    if (g_binkDc && g_binkOld) {
        SelectObject(g_binkDc, g_binkOld);
        g_binkOld = nullptr;
    }
    if (g_binkBmp) {
        DeleteObject(g_binkBmp);
        g_binkBmp = nullptr;
    }
    if (g_binkDc) {
        DeleteDC(g_binkDc);
        g_binkDc = nullptr;
    }
    g_binkBits = nullptr;
    g_binkW = g_binkH = 0;
}

bool EnsureBinkCanvas(int w, int h) {
    if (w <= 0 || h <= 0) return false;
    if (g_binkDc && g_binkBits && g_binkW == w && g_binkH == h) return true;
    DestroyBinkCanvas();

    BITMAPINFO bmi = {};
    bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    bmi.bmiHeader.biWidth = w;
    bmi.bmiHeader.biHeight = -h; // top-down 32-bit BGRA (matches BINKSURFACE32 = 3)
    bmi.bmiHeader.biPlanes = 1;
    bmi.bmiHeader.biBitCount = 32;
    bmi.bmiHeader.biCompression = BI_RGB;

    HDC screen = GetDC(nullptr);
    g_binkDc = CreateCompatibleDC(screen);
    g_binkBmp = CreateDIBSection(screen, &bmi, DIB_RGB_COLORS, &g_binkBits, nullptr, 0);
    ReleaseDC(nullptr, screen);

    if (!g_binkDc || !g_binkBmp || !g_binkBits) {
        DestroyBinkCanvas();
        return false;
    }
    g_binkOld = static_cast<HBITMAP>(SelectObject(g_binkDc, g_binkBmp));
    g_binkW = w;
    g_binkH = h;
    return true;
}

int WINAPI Hook_BinkCopyToBuffer(
    void* bink, void* dest, int destpitch, uint32_t destheight,
    uint32_t destx, uint32_t desty, uint32_t flags)
{
    auto orig = *reinterpret_cast<BinkCopyToBufferFn const*>(kIatBinkCopyToBuffer);
    if (!orig) return 0;

    if (bink && g_st.hwndMain) {
        const uint32_t bw = reinterpret_cast<const uint32_t*>(bink)[0];
        const uint32_t bh = reinterpret_cast<const uint32_t*>(bink)[1];
        if (bw >= 64 && bw <= 4096 && bh >= 64 && bh <= 4096 &&
            EnsureBinkCanvas(static_cast<int>(bw), static_cast<int>(bh)))
        {
            // BINKSURFACE32 = 3 (32-bit BGRX matching CreateDIBSection BI_RGB 32bpp)
            return orig(bink, g_binkBits, g_binkW * 4, bh, 0, 0, 3);
        }
    }
    return orig(bink, dest, destpitch, destheight, destx, desty, flags);
}

void WINAPI Hook_BinkBufferBlit(void* buf, void* rects, uint32_t numrects) {
    if (g_binkDc && g_binkW > 0 && g_binkH > 0 && g_st.hwndMain) {
        CalcViewport(g_st.hwndMain);
        HDC hdc = GetDC(g_st.hwndMain);
        if (hdc) {
            // Paint clean black pillarbox/letterbox bars around the 4:3 intro video viewport
            if (g_vp.vpX > 0) {
                RECT leftBar  = { 0, 0, g_vp.vpX, g_vp.clientH };
                RECT rightBar = { g_vp.vpX + g_vp.vpW, 0, g_vp.clientW, g_vp.clientH };
                FillRect(hdc, &leftBar, g_hBrushBlack);
                FillRect(hdc, &rightBar, g_hBrushBlack);
            }
            if (g_vp.vpY > 0) {
                RECT topBar = { 0, 0, g_vp.clientW, g_vp.vpY };
                RECT botBar = { 0, g_vp.vpY + g_vp.vpH, g_vp.clientW, g_vp.clientH };
                FillRect(hdc, &topBar, g_hBrushBlack);
                FillRect(hdc, &botBar, g_hBrushBlack);
            }
            SetStretchBltMode(hdc, HALFTONE);
            SetBrushOrgEx(hdc, 0, 0, nullptr);
            StretchBlt(hdc, g_vp.vpX, g_vp.vpY, g_vp.vpW, g_vp.vpH,
                       g_binkDc, 0, 0, g_binkW, g_binkH, SRCCOPY);
            ReleaseDC(g_st.hwndMain, hdc);
        }
        return;
    }
    auto orig = *reinterpret_cast<BinkBufferBlitFn const*>(kIatBinkBufferBlit);
    if (orig) orig(buf, rects, numrects);
}

void WINAPI Hook_BinkBufferClose(void* buf) {
    DestroyBinkCanvas();
    auto orig = *reinterpret_cast<BinkBufferCloseFn const*>(kIatBinkBufferClose);
    if (orig) orig(buf);
}

// Hook for CA.exe SetWindowLongA sites (0x4D955A, 0x4D9594, 0x7830C1, 0x783107)
// Prevents CA.exe startup & native Windowed-mode toggle from stripping WS_THICKFRAME/WS_MAXIMIZEBOX or breaking borderless.
LONG WINAPI Hook_CA_SetWindowLongA(HWND hwnd, int nIndex, LONG dwNewLong) {
    if (hwnd == g_st.hwndMain && nIndex == GWL_STYLE && !g_st.inApply) {
        return GetWindowLongA(hwnd, GWL_STYLE);
    }
    return SetWindowLongA(hwnd, nIndex, dwNewLong);
}

// Hook for CA.exe SetWindowPos sites (0x4D905E, 0x4D95D1, 0x78316D)
// Prevents CA.exe startup (0x4D905E) & mode switch from shrinking the user's saved resolution back to 800x600!
BOOL WINAPI Hook_CA_SetWindowPos(
    HWND hwnd, HWND hWndInsertAfter, int X, int Y, int cx, int cy, UINT uFlags)
{
    if (hwnd == g_st.hwndMain && !g_st.inApply && !(uFlags & SWP_NOSIZE)) {
        ApplyDisplayGeometry(hwnd);
        return TRUE;
    }
    return SetWindowPos(hwnd, hWndInsertAfter, X, Y, cx, cy, uFlags);
}

// Hook for ScreenToClient at 0x0079F426 (CA input), 0x004D9BDF (WM_NCHITTEST), 0x00B960BE (.cnlogin)
BOOL WINAPI Hook_ScreenToClientMapped(HWND hwnd, LPPOINT lpPoint) {
    if (!ScreenToClient(hwnd, lpPoint)) return FALSE;
    if (hwnd == g_st.hwndMain && lpPoint) {
        if (UI_ShouldSuppressGameCursor()) {
            lpPoint->x = -100;
            lpPoint->y = -100;
            return TRUE;
        }
        int lx = 0, ly = 0;
        MapClientToLogical(lpPoint->x, lpPoint->y, &lx, &ly);
        lpPoint->x = lx;
        lpPoint->y = ly;
    }
    return TRUE;
}

// Hook for GetClientRect at 0x00B960D1 (.cnlogin)
BOOL WINAPI Hook_CnLoginGetClientRect(HWND hwnd, LPRECT lpRect) {
    if (hwnd == g_st.hwndMain && lpRect) {
        lpRect->left = 0;
        lpRect->top = 0;
        lpRect->right = kLogicalW;
        lpRect->bottom = kLogicalH;
        return TRUE;
    }
    return GetClientRect(hwnd, lpRect);
}

// =============================================================================
// CharacterSelect.dll Integration (Zero Double-Mapping + Style Protection)
// =============================================================================
LRESULT CALLBACK CustomWndProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp);

LRESULT CALLBACK MyOuterWndProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    WNDPROC ownerProc = g_st.charSelOwnerProc;
    if (!ownerProc) {
        return CustomWndProc(hwnd, msg, wp, lp);
    }

    // Save raw physical mouse lParam so CustomWndProc never double-maps when OwnerProc forwards to it!
    const bool isMouseClient = (msg >= WM_MOUSEFIRST && msg <= WM_MOUSELAST && msg != WM_MOUSEWHEEL);
    LPARAM mappedLp = lp;

    // If our in-game settings panel or embedded button owns the interaction, let CustomWndProc handle it first!
    if (g_st.uiPanelOpen || g_st.btnDragging || g_st.btnDown) {
        return CustomWndProc(hwnd, msg, wp, lp);
    }

    if (isMouseClient && (g_vp.vpX > 0 || g_vp.vpY > 0) && g_vp.vpW > 0 && g_vp.vpH > 0) {
        int px = GET_X_LPARAM(lp);
        int py = GET_Y_LPARAM(lp);
        int mx = -1, my = -1;
        if (px >= g_vp.vpX && px < g_vp.vpX + g_vp.vpW) {
            mx = MulDiv(px - g_vp.vpX, g_vp.clientW, g_vp.vpW);
        }
        if (py >= g_vp.vpY && py < g_vp.vpY + g_vp.vpH) {
            my = MulDiv(py - g_vp.vpY, g_vp.clientH, g_vp.vpH);
        }
        mappedLp = MAKELPARAM(static_cast<short>(mx), static_cast<short>(my));
    }

    bool prevInOuter = g_st.inOuterDispatch;
    LPARAM prevOrigLp = g_st.outerOrigLParam;
    UINT prevOrigMsg = g_st.outerOrigMsg;

    g_st.inOuterDispatch = true;
    g_st.outerOrigMsg = msg;
    g_st.outerOrigLParam = lp;

    LRESULT res = CallWindowProcW(ownerProc, hwnd, msg, wp, mappedLp);

    g_st.inOuterDispatch = prevInOuter;
    g_st.outerOrigLParam = prevOrigLp;
    g_st.outerOrigMsg = prevOrigMsg;
    return res;
}

LONG WINAPI Hook_CharSel_SetWindowLongW(HWND hwnd, int nIndex, LONG dwNewLong) {
    if (hwnd == g_st.hwndMain) {
        if (nIndex == GWL_WNDPROC) {
            if (dwNewLong == reinterpret_cast<LONG>(CustomWndProc)) {
                g_st.charSelOwnerProc = nullptr;
                return g_charSelOrigSetWindowLongW(hwnd, nIndex, dwNewLong);
            }
            g_st.charSelOwnerProc = reinterpret_cast<WNDPROC>(dwNewLong);
            g_charSelOrigSetWindowLongW(hwnd, nIndex, reinterpret_cast<LONG>(MyOuterWndProc));
            return reinterpret_cast<LONG>(CustomWndProc);
        }
        if (nIndex == GWL_STYLE) {
            // Prevent CharacterSelect.dll DestroyPanel() from overwriting borderless/windowed style!
            // Keep WS_CLIPCHILDREN intact while preserving our current display geometry style.
            LONG cur = GetWindowLongW(hwnd, GWL_STYLE);
            if ((dwNewLong & WS_CLIPCHILDREN) && !(cur & WS_CLIPCHILDREN)) {
                return g_charSelOrigSetWindowLongW(hwnd, nIndex, cur | WS_CLIPCHILDREN);
            }
            return cur;
        }
    }
    return g_charSelOrigSetWindowLongW(hwnd, nIndex, dwNewLong);
}

void TryHookCharacterSelect() {
    if (g_st.charSelHooked) return;
    HMODULE hMod = GetModuleHandleA("CharacterSelect.dll");
    if (!hMod) return;
    g_st.charSelHooked = true;

    auto* base = reinterpret_cast<uint8_t*>(hMod);
    auto* dos = reinterpret_cast<IMAGE_DOS_HEADER*>(base);
    if (dos->e_magic != IMAGE_DOS_SIGNATURE) return;
    auto* nt = reinterpret_cast<IMAGE_NT_HEADERS32*>(base + dos->e_lfanew);
    if (nt->Signature != IMAGE_NT_SIGNATURE) return;

    DWORD impRva = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT].VirtualAddress;
    if (!impRva) return;
    auto* imp = reinterpret_cast<IMAGE_IMPORT_DESCRIPTOR*>(base + impRva);
    for (; imp->Name; ++imp) {
        const char* dllName = reinterpret_cast<const char*>(base + imp->Name);
        if (lstrcmpiA(dllName, "USER32.dll") != 0) continue;

        auto* oft = reinterpret_cast<IMAGE_THUNK_DATA32*>(
            base + (imp->OriginalFirstThunk ? imp->OriginalFirstThunk : imp->FirstThunk));
        auto* ft = reinterpret_cast<IMAGE_THUNK_DATA32*>(base + imp->FirstThunk);
        for (; oft->u1.AddressOfData; ++oft, ++ft) {
            if (oft->u1.Ordinal & IMAGE_ORDINAL_FLAG32) continue;
            auto* ibn = reinterpret_cast<IMAGE_IMPORT_BY_NAME*>(base + oft->u1.AddressOfData);
            if (lstrcmpA(reinterpret_cast<const char*>(ibn->Name), "SetWindowLongW") == 0) {
                DWORD oldProt = 0;
                if (VirtualProtect(&ft->u1.Function, sizeof(DWORD), PAGE_READWRITE, &oldProt)) {
                    g_charSelOrigSetWindowLongW = reinterpret_cast<SetWindowLongWFn>(ft->u1.Function);
                    ft->u1.Function = reinterpret_cast<DWORD>(Hook_CharSel_SetWindowLongW);
                    DWORD dummy = 0;
                    VirtualProtect(&ft->u1.Function, sizeof(DWORD), oldProt, &dummy);
                }
                return;
            }
        }
    }
}

void InstallRuntimeHooks() {
    if (g_st.hooksInstalled) return;
    g_st.hooksInstalled = true;

    // Verify we are hosted inside CA.exe (fixed image base 0x00400000)
    if (GetModuleHandleA(nullptr) != reinterpret_cast<HMODULE>(0x00400000)) {
        return;
    }

    // Verify CA.exe D3D9 ForceWindowed signature: `89 15 AC 8C A4 00` at 0x007831E2
    const uint8_t* sig = reinterpret_cast<const uint8_t*>(0x007831E2);
    if (sig[0] == 0x89 && sig[1] == 0x15 && sig[2] == 0xAC && sig[3] == 0x8C) {
        g_st.isCaExe = true;

        PatchRel32(0x007831E2, 0xE8, reinterpret_cast<const void*>(Trampoline_ForceWindowed), 1);
        PatchRel32(0x00782E50, 0xE9, reinterpret_cast<const void*>(Trampoline_ToggleFullscreen), 0);
        PatchRel32(0x0077E727, 0xE8, reinterpret_cast<const void*>(Trampoline_Present), 6);
        PatchRel32(0x0079F426, 0xE8, reinterpret_cast<const void*>(Hook_ScreenToClientMapped), 1);

        // Also hook WM_NCHITTEST ScreenToClient at 0x004D9BDF (`FF 15 2C 94 88 00`)
        const uint8_t* hitSig = reinterpret_cast<const uint8_t*>(0x004D9BDF);
        if (hitSig[0] == 0xFF && hitSig[1] == 0x15 && hitSig[2] == 0x2C && hitSig[3] == 0x94) {
            PatchRel32(0x004D9BDF, 0xE8, reinterpret_cast<const void*>(Hook_ScreenToClientMapped), 1);
        }

        // D3D9 CreateDevice at 0x00782B94 (`8B 41 40 FF D0` = 5B)
        PatchRel32(0x00782B94, 0xE8, reinterpret_cast<const void*>(Hook_D3D9CreateDevice), 0);

        // FIXED P0-1: All 3 native Reset sites (11B each: `8B 51 40 | 68 C8 8C A4 00 | 50 | FF D2`)
        // Write exact 6B prefix `68 C8 8C A4 00 50` (push 0xA48CC8; push eax) + 5B `call Hook_D3D9Reset` = 11B!
        const uintptr_t resetSites[3] = { 0x0077FF8E, 0x00781601, 0x00782F95 };
        const uint8_t resetPrefix[6] = { 0x68, 0xC8, 0x8C, 0xA4, 0x00, 0x50 };
        for (uintptr_t va : resetSites) {
            const uint8_t* p = reinterpret_cast<const uint8_t*>(va);
            if (p[0] == 0x8B && p[1] == 0x51 && p[2] == 0x40 && p[3] == 0x68) {
                PatchBytes(va, resetPrefix, sizeof(resetPrefix));
                PatchRel32(va + 6, 0xE8, reinterpret_cast<const void*>(Hook_D3D9Reset), 0);
            }
        }

        // PreBeginScene (0x0077FF10, 7B) & AfterBeginScene (0x0078009E, 7B)
        PatchRel32(0x0077FF10, 0xE8, reinterpret_cast<const void*>(Trampoline_PreBeginScene), 2);
        PatchRel32(0x0078009E, 0xE8, reinterpret_cast<const void*>(Trampoline_AfterBeginScene), 2);

        // FIXED P0-2: FadeHelper BeginScene at 0x00781415 (11B: `8B 08 8B 91 A4 00 00 00 50 FF D2`)
        const uint8_t* fadeBeginSig = reinterpret_cast<const uint8_t*>(0x00781415);
        if (fadeBeginSig[0] == 0x8B && fadeBeginSig[1] == 0x08 && fadeBeginSig[2] == 0x8B && fadeBeginSig[3] == 0x91) {
            PatchRel32(0x00781415, 0xE8, reinterpret_cast<const void*>(Trampoline_FadeBeginScene), 6);
        }

        // EndScene at 0x00780109 (11B, fade>=255 jump target)
        PatchRel32(0x00780109, 0xE8, reinterpret_cast<const void*>(CompositeAndEndSceneEntry), 6);

        // FadeHelper EndScene at 0x00781446 (16B: `A1 34 8E A4 00 8B 08 8B 91 A8 00 00 00 50 FF D2`)
        const uint8_t* fadeEndSig = reinterpret_cast<const uint8_t*>(0x00781446);
        if (fadeEndSig[0] == 0xA1 && fadeEndSig[1] == 0x34 && fadeEndSig[2] == 0x8E && fadeEndSig[3] == 0xA4) {
            PatchRel32(0x00781446, 0xE8, reinterpret_cast<const void*>(CompositeAndEndSceneEntry), 11);
        }

        // Redirect all 4 GetBackBuffer sites (5B: `8B 41 48 FF D0`) to return our 800x600 logical rtSurf!
        // Fixes zoomed-in corner flash during FadeHelper (0x00781295) scene transitions & screen captures.
        const uintptr_t getBackBufSites[4] = { 0x0077E595, 0x0077F45E, 0x00781295, 0x00782D4F };
        for (uintptr_t va : getBackBufSites) {
            const uint8_t* p = reinterpret_cast<const uint8_t*>(va);
            if (p[0] == 0x8B && p[1] == 0x41 && p[2] == 0x48 && p[3] == 0xFF && p[4] == 0xD0) {
                PatchRel32(va, 0xE8, reinterpret_cast<const void*>(Hook_D3D9GetBackBuffer), 0);
            }
        }

        // Redirect both GetRenderTarget(0) sites (8B: `8B 81 98 00 00 00 FF D0`) to return 800x600 rtSurf!
        const uintptr_t getRtSites[2] = { 0x0077F2BD, 0x0077FD79 };
        for (uintptr_t va : getRtSites) {
            const uint8_t* p = reinterpret_cast<const uint8_t*>(va);
            if (p[0] == 0x8B && p[1] == 0x81 && p[2] == 0x98 && p[3] == 0x00 &&
                p[4] == 0x00 && p[5] == 0x00 && p[6] == 0xFF && p[7] == 0xD0)
            {
                PatchRel32(va, 0xE8, reinterpret_cast<const void*>(Hook_D3D9GetRenderTarget), 3);
            }
        }

        // P0-1: Prevent CA.exe startup (0x004D905E) & SwitchWinMode/D3D9_SetWin from resetting saved
        // resolution back to 800x600 or stripping WS_THICKFRAME/WS_MAXIMIZEBOX!
        const uintptr_t setWinPosSites[3] = { 0x004D905E, 0x004D95D1, 0x0078316D };
        for (uintptr_t va : setWinPosSites) {
            const uint8_t* p = reinterpret_cast<const uint8_t*>(va);
            if (p[0] == 0xFF && p[1] == 0x15 && p[2] == 0x50 && p[3] == 0x94 && p[4] == 0x88 && p[5] == 0x00) {
                PatchRel32(va, 0xE8, reinterpret_cast<const void*>(Hook_CA_SetWindowPos), 1);
            }
        }
        const uintptr_t setWinLongSites[4] = { 0x004D955A, 0x004D9594, 0x007830C1, 0x00783107 };
        for (uintptr_t va : setWinLongSites) {
            const uint8_t* p = reinterpret_cast<const uint8_t*>(va);
            if (p[0] == 0xFF && p[1] == 0x15 && p[2] == 0x10 && p[3] == 0x94 && p[4] == 0x88 && p[5] == 0x00) {
                PatchRel32(va, 0xE8, reinterpret_cast<const void*>(Hook_CA_SetWindowLongA), 1);
            }
        }

        // Intro Bink video (nm.bik / NEXON LOGO): scale & center smoothly into current 4:3 viewport!
        const uint8_t* binkCopySig = reinterpret_cast<const uint8_t*>(0x004D8DB1);
        if (binkCopySig[0] == 0xFF && binkCopySig[1] == 0x15 && binkCopySig[2] == 0x60 && binkCopySig[3] == 0x96) {
            PatchRel32(0x004D8DB1, 0xE8, reinterpret_cast<const void*>(Hook_BinkCopyToBuffer), 1);
        }
        const uint8_t* binkBlitSig = reinterpret_cast<const uint8_t*>(0x004D8DDA);
        if (binkBlitSig[0] == 0xFF && binkBlitSig[1] == 0x15 && binkBlitSig[2] == 0x48 && binkBlitSig[3] == 0x96) {
            PatchRel32(0x004D8DDA, 0xE8, reinterpret_cast<const void*>(Hook_BinkBufferBlit), 1);
        }
        const uint8_t* binkCloseSig = reinterpret_cast<const uint8_t*>(0x004D8D73);
        if (binkCloseSig[0] == 0xFF && binkCloseSig[1] == 0x15 && binkCloseSig[2] == 0x58 && binkCloseSig[3] == 0x96) {
            PatchRel32(0x004D8D73, 0xE8, reinterpret_cast<const void*>(Hook_BinkBufferClose), 1);
        }

        // Hook COptionDialog::Render vtable slot (0x00895A5C -> 0x00489606) for native 3rd tab integration
        auto* vtblSlot = reinterpret_cast<uintptr_t*>(kAddrOptionDlgVtblSlot);
        if (*vtblSlot == kAddrOptionDlgRender) {
            DWORD oldProt = 0;
            if (VirtualProtect(vtblSlot, sizeof(uintptr_t), PAGE_READWRITE, &oldProt)) {
                g_origOptionDlgRender = reinterpret_cast<OptionRenderFn>(*vtblSlot);
                *vtblSlot = reinterpret_cast<uintptr_t>(&Hook_OptionDialog_Render);
                DWORD dummy = 0;
                VirtualProtect(vtblSlot, sizeof(uintptr_t), oldProt, &dummy);
            }
        }
    }

    // Optional .cnlogin patch section hooks
    const uint8_t* cnSig = reinterpret_cast<const uint8_t*>(0x00B960BE);
    if (cnSig[0] == 0xFF && cnSig[1] == 0x15) {
        PatchRel32(0x00B960BE, 0xE8, reinterpret_cast<const void*>(Hook_ScreenToClientMapped), 1);
        PatchRel32(0x00B960D1, 0xE8, reinterpret_cast<const void*>(Hook_CnLoginGetClientRect), 1);
    }
}

LRESULT CALLBACK CustomWndProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
    if (!g_st.charSelHooked) {
        TryHookCharacterSelect();
    }

    // Restore original physical client coordinates if forwarded through CharacterSelect OwnerProc
    if (g_st.inOuterDispatch && msg == g_st.outerOrigMsg) {
        lp = g_st.outerOrigLParam;
    }

    // Prevent CA.exe ANSI UTF-8 mojibake ("醅醅X") from overwriting clean Unicode title "泡泡堂"
    if (msg == WM_SETTEXT) {
        EnforceCleanWindowTitle(hwnd);
        return TRUE;
    }

    // 1. Hotkeys (F10 = toggle in-game settings panel, F11 = borderless fullscreen)
    if (msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN) {
        if (wp == VK_F10) {
            UI_TogglePanel();
            return 0;
        }
        if (wp == VK_F11) {
            ToggleBorderlessFullscreen();
            return 0;
        }
    }

    // 2. System menu item ("显示与分辨率设置 (F10)")
    if (msg == WM_SYSCOMMAND && (wp & 0xFFF0) == kSysMenuSettingsCmd) {
        UI_OpenPanel();
        return 0;
    }

    // 3. In-game PopTag UI overlay (embedded button, native OptionDialog 3rd tab & settings panel)
    LRESULT uiResult = 0;
    if (UI_HandleWindowMessage(hwnd, msg, wp, lp, &uiResult)) {
        if (msg == WM_MOUSEMOVE && UI_ShouldSuppressGameCursor() && g_st.origWndProc) {
            // Park CA.exe's cached CCursor off-screen so there is never a stale second cursor
            CallWindowProcA(g_st.origWndProc, hwnd, WM_MOUSEMOVE, 0, MAKELPARAM(-100, -100));
        }
        return uiResult;
    }

    // 4. Reverse-map mouse client coordinates to logical 800x600 for CA.exe
    if (msg >= WM_MOUSEFIRST && msg <= WM_MOUSELAST) {
        if (msg == WM_MOUSEWHEEL) {
            POINT pt = { GET_X_LPARAM(lp), GET_Y_LPARAM(lp) };
            ScreenToClient(hwnd, &pt);
            int lx = 0, ly = 0;
            MapClientToLogical(pt.x, pt.y, &lx, &ly);
            pt.x = lx;
            pt.y = ly;
            ClientToScreen(hwnd, &pt);
            lp = MAKELPARAM(static_cast<short>(pt.x), static_cast<short>(pt.y));
        } else {
            int lx = 0, ly = 0;
            MapClientToLogical(GET_X_LPARAM(lp), GET_Y_LPARAM(lp), &lx, &ly);
            lp = MAKELPARAM(static_cast<short>(lx), static_cast<short>(ly));
        }
        return CallWindowProcA(g_st.origWndProc, hwnd, msg, wp, lp);
    }

    // 5. Allow arbitrary window resizing from 640x480 up to 7680x4320
    if (msg == WM_GETMINMAXINFO) {
        CallWindowProcA(g_st.origWndProc, hwnd, msg, wp, lp);
        auto* mmi = reinterpret_cast<MINMAXINFO*>(lp);
        if (mmi) {
            mmi->ptMinTrackSize.x = kMinResW;
            mmi->ptMinTrackSize.y = kMinResH;
            mmi->ptMaxTrackSize.x = kMaxResW;
            mmi->ptMaxTrackSize.y = kMaxResH;
        }
        return 0;
    }

    // 6. Avoid GDI flicker when D3D9 offscreen composite owns the backbuffer
    if (msg == WM_ERASEBKGND) {
        if (g_st.rtTex) return 1;
        CalcViewport(hwnd);
        if (g_vp.vpX > 0 || g_vp.vpY > 0) {
            HDC hdc = reinterpret_cast<HDC>(wp);
            RECT rc = {};
            GetClientRect(hwnd, &rc);
            ExcludeClipRect(hdc, g_vp.destRect.left, g_vp.destRect.top,
                            g_vp.destRect.right, g_vp.destRect.bottom);
            FillRect(hdc, &rc, g_hBrushBlack);
            return 1;
        }
        return CallWindowProcA(g_st.origWndProc, hwnd, msg, wp, lp);
    }

    if (msg == WM_PAINT) {
        if (!g_st.rtTex) {
            CalcViewport(hwnd);
            if (g_vp.vpX > 0 || g_vp.vpY > 0) {
                PAINTSTRUCT ps = {};
                HDC hdc = BeginPaint(hwnd, &ps);
                RECT rc = {};
                GetClientRect(hwnd, &rc);
                ExcludeClipRect(hdc, g_vp.destRect.left, g_vp.destRect.top,
                                g_vp.destRect.right, g_vp.destRect.bottom);
                FillRect(hdc, &rc, g_hBrushBlack);
                EndPaint(hwnd, &ps);
                return 0;
            }
        }
        return CallWindowProcA(g_st.origWndProc, hwnd, msg, wp, lp);
    }

    // 7. Smooth resize drag: defer D3D9 device Reset until WM_EXITSIZEMOVE!
    if (msg == WM_ENTERSIZEMOVE) {
        g_st.inSizeMove = true;
        RECT rc = {};
        if (GetClientRect(hwnd, &rc)) {
            g_st.sizeMoveStartW = rc.right - rc.left;
            g_st.sizeMoveStartH = rc.bottom - rc.top;
        }
        return CallWindowProcA(g_st.origWndProc, hwnd, msg, wp, lp);
    }

    if (msg == WM_EXITSIZEMOVE) {
        g_st.inSizeMove = false;
        CalcViewport(hwnd);
        if (g_st.isCaExe && (g_vp.clientW != g_st.rtBackW || g_vp.clientH != g_st.rtBackH)) {
            g_st.needReset = true;
        }
        // P1-1: Only persist & sync custom W/H when the user actually resized the window
        // (dragging the title bar to move never clobbers clamped presets like 2560x1440!)
        if (!g_cfg.borderless && !IsZoomed(hwnd)) {
            RECT rc = {};
            if (GetClientRect(hwnd, &rc) && rc.right >= kMinResW && rc.bottom >= kMinResH) {
                const bool sizeChanged = (rc.right != g_st.sizeMoveStartW || rc.bottom != g_st.sizeMoveStartH);
                if (sizeChanged) {
                    g_cfg.width = rc.right;
                    g_cfg.height = rc.bottom;
                    SaveConfig();
                    UI_SyncEditBuffersFromConfig();
                }
            }
        }
        UI_InvalidatePanelTexture();
        UI_InvalidateButtonTexture();
        return CallWindowProcA(g_st.origWndProc, hwnd, msg, wp, lp);
    }

    if (msg == WM_SIZE) {
        LRESULT r = CallWindowProcA(g_st.origWndProc, hwnd, msg, wp, lp);
        if (wp != SIZE_MINIMIZED) {
            CalcViewport(hwnd);
            if (g_st.isCaExe && !g_st.inSizeMove &&
                (g_vp.clientW != g_st.rtBackW || g_vp.clientH != g_st.rtBackH))
            {
                g_st.needReset = true;
            }
            UI_InvalidatePanelTexture();
            UI_InvalidateButtonTexture();
            if (g_vp.vpX > 0 || g_vp.vpY > 0) {
                InvalidateRect(hwnd, nullptr, TRUE);
            }
        }
        return r;
    }

    if (msg == WM_DESTROY) {
        DestroyBinkCanvas();
        D3D_ReleaseAll();
        return CallWindowProcA(g_st.origWndProc, hwnd, msg, wp, lp);
    }

    return CallWindowProcA(g_st.origWndProc, hwnd, msg, wp, lp);
}

} // namespace

// =============================================================================
// Public Internal Helpers
// =============================================================================

int ClampInt(int v, int lo, int hi) {
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

int GetCurrentStageId() {
    if (!g_st.isCaExe) return kStageLogin;
    void* mainObj = *reinterpret_cast<void**>(kAddrMainGamePtr);
    if (!mainObj) return kStageUnknown;
    return *reinterpret_cast<int*>(reinterpret_cast<char*>(mainObj) + 0xC0);
}

bool IsOptionDialogTopmost() {
    if (!g_st.optDlgVisible || !g_st.optDlgPtr) return false;
    if (!g_st.isCaExe) return true;
    // BlockListDialog (0x00994A28) or KeySettingDialog / SoftKey (0x00994A4C) opened over COptionDialog
    if (*reinterpret_cast<void* const*>(0x00994A28) != nullptr) return false;
    if (*reinterpret_cast<void* const*>(0x00994A4C) != nullptr) return false;
    // Universal CA.exe CDialog::DoModal topmost check:
    // g_pUIManager ([0x00994A2C]) + 0x48 = active top modal handle; CDialog + 0x74 = this dialog handle
    void* uiMgr = *reinterpret_cast<void* const*>(0x00994A2C);
    if (uiMgr) {
        uint32_t topModal = *reinterpret_cast<const uint32_t*>(reinterpret_cast<const char*>(uiMgr) + 0x48);
        uint32_t selfId   = *reinterpret_cast<const uint32_t*>(reinterpret_cast<const char*>(g_st.optDlgPtr) + 0x74);
        if (topModal != 0 && selfId != 0 && topModal != selfId) {
            return false;
        }
    }
    return true;
}

void ParkGameCursorOffscreen() {
    if (g_st.origWndProc && g_st.hwndMain) {
        CallWindowProcA(g_st.origWndProc, g_st.hwndMain, WM_MOUSEMOVE, 0, MAKELPARAM(-100, -100));
    }
}

void SyncGameCursorToClient(int cx, int cy) {
    if (g_st.origWndProc && g_st.hwndMain) {
        int lx = 0, ly = 0;
        MapClientToLogical(cx, cy, &lx, &ly);
        CallWindowProcA(g_st.origWndProc, g_st.hwndMain, WM_MOUSEMOVE, 0,
                        MAKELPARAM(static_cast<short>(lx), static_cast<short>(ly)));
    }
}

void GetEffectiveButtonLogicalRect(int& outX, int& outY, int& outW, int& outH) {
    const int stage = GetCurrentStageId();
    if (stage == kStageLogin) {
        outW = 88;
        outH = 28;
        if (g_cfg.customBtnPos) {
            outX = ClampInt(g_cfg.btnX, 0, kLogicalW - outW);
            outY = ClampInt(g_cfg.btnY, 0, kLogicalH - outH);
        } else {
            // Centered cleanly inside LoginStage's reserved bottom-right blue box (693,485)-(790,545)
            outX = 698;
            outY = 501;
        }
        return;
    }

    // Lobby / Room / Shop / other stages: compact top-right docked crystal button
    outW = 60;
    outH = 22;
    if (g_cfg.customBtnPos) {
        outX = ClampInt(g_cfg.btnX, 0, kLogicalW - outW);
        outY = ClampInt(g_cfg.btnY, 0, kLogicalH - outH);
    } else {
        outX = 736;
        outY = 4;
    }
}

bool IsButtonVisibleNow() {
    const int stage = GetCurrentStageId();
    // On LoginStage there is no in-game "菜单 -> 设置" dialog, so keep the cleanly docked bottom-right button
    if (stage == kStageLogin) return true;
    // Inside Lobby/Room/Shop/Game: hidden by default (access via native "菜单 -> 设置 -> 画面设置")
    if (!g_cfg.showBtn) return false;
    if (g_cfg.hideBtnInGame && stage == kStageGame) return false;
    return true;
}

void LoadConfig() {
    EnsureIniPath();
    g_cfg.configVer     = GetPrivateProfileIntW(L"Display", L"ConfigVer", 0, g_st.iniPath);
    g_cfg.width         = ClampInt(GetPrivateProfileIntW(L"Display", L"Width", 800, g_st.iniPath), kMinResW, kMaxResW);
    g_cfg.height        = ClampInt(GetPrivateProfileIntW(L"Display", L"Height", 600, g_st.iniPath), kMinResH, kMaxResH);
    g_cfg.borderless    = GetPrivateProfileIntW(L"Display", L"Borderless", 0, g_st.iniPath) ? 1 : 0;
    g_cfg.keepAspect    = GetPrivateProfileIntW(L"Display", L"KeepAspect", 1, g_st.iniPath) ? 1 : 0;
    g_cfg.showBtn       = GetPrivateProfileIntW(L"Display", L"ShowButton", 0, g_st.iniPath) ? 1 : 0;
    g_cfg.hideBtnInGame = GetPrivateProfileIntW(L"Display", L"HideBtnInGame", 1, g_st.iniPath) ? 1 : 0;
    g_cfg.sharpMode     = ClampInt(GetPrivateProfileIntW(L"Display", L"SharpMode", kSharpCas, g_st.iniPath), 0, 2);
    g_cfg.customBtnPos  = GetPrivateProfileIntW(L"Display", L"CustomBtnPos", 0, g_st.iniPath) ? 1 : 0;
    g_cfg.btnX          = ClampInt(GetPrivateProfileIntW(L"Display", L"BtnX", 736, g_st.iniPath), 0, kLogicalW - 60);
    g_cfg.btnY          = ClampInt(GetPrivateProfileIntW(L"Display", L"BtnY", 4, g_st.iniPath), 0, kLogicalH - 22);

    // Migrate old v1/v2/v3 configs: clean mode without floating lobby button (use native Menu -> Settings -> 画面设置)
    if (g_cfg.configVer < 4) {
        g_cfg.showBtn = 0;
        g_cfg.customBtnPos = 0;
    }
}

void SaveConfig() {
    EnsureIniPath();
    g_cfg.configVer = 4;
    WriteIniInt(L"ConfigVer",     g_cfg.configVer);
    WriteIniInt(L"Width",         g_cfg.width);
    WriteIniInt(L"Height",        g_cfg.height);
    WriteIniInt(L"Borderless",    g_cfg.borderless);
    WriteIniInt(L"KeepAspect",    g_cfg.keepAspect);
    WriteIniInt(L"ShowButton",    g_cfg.showBtn);
    WriteIniInt(L"HideBtnInGame", g_cfg.hideBtnInGame);
    WriteIniInt(L"SharpMode",     g_cfg.sharpMode);
    WriteIniInt(L"CustomBtnPos",  g_cfg.customBtnPos);
    WriteIniInt(L"BtnX",          g_cfg.btnX);
    WriteIniInt(L"BtnY",          g_cfg.btnY);
}

void CalcViewport(HWND hwnd) {
    if (!hwnd) hwnd = g_st.hwndMain;
    RECT rc = {};
    if (!hwnd || !GetClientRect(hwnd, &rc) || rc.right <= 0 || rc.bottom <= 0) {
        g_vp.clientW = kLogicalW;
        g_vp.clientH = kLogicalH;
        g_vp.vpX = 0;
        g_vp.vpY = 0;
        g_vp.vpW = kLogicalW;
        g_vp.vpH = kLogicalH;
    } else {
        int cw = rc.right - rc.left;
        int ch = rc.bottom - rc.top;
        g_vp.clientW = cw;
        g_vp.clientH = ch;

        if (!g_cfg.keepAspect) {
            g_vp.vpX = 0;
            g_vp.vpY = 0;
            g_vp.vpW = cw;
            g_vp.vpH = ch;
        } else {
            // Compare cw/ch vs 4/3 using 64-bit math to avoid overflow at 8K
            int64_t lhs = static_cast<int64_t>(cw) * 3;
            int64_t rhs = static_cast<int64_t>(ch) * 4;
            if (lhs > rhs) {
                int vw = MulDiv(ch, 4, 3);
                if (vw > cw) vw = cw;
                g_vp.vpW = vw;
                g_vp.vpH = ch;
                g_vp.vpX = (cw - vw) / 2;
                g_vp.vpY = 0;
            } else if (lhs < rhs) {
                int vh = MulDiv(cw, 3, 4);
                if (vh > ch) vh = ch;
                g_vp.vpW = cw;
                g_vp.vpH = vh;
                g_vp.vpX = 0;
                g_vp.vpY = (ch - vh) / 2;
            } else {
                g_vp.vpX = 0;
                g_vp.vpY = 0;
                g_vp.vpW = cw;
                g_vp.vpH = ch;
            }
        }
    }

    g_vp.destRect.left   = g_vp.vpX;
    g_vp.destRect.top    = g_vp.vpY;
    g_vp.destRect.right  = g_vp.vpX + g_vp.vpW;
    g_vp.destRect.bottom = g_vp.vpY + g_vp.vpH;
}

void MapClientToLogical(int cx, int cy, int* outX, int* outY) {
    if (!outX || !outY) return;
    if (g_vp.vpW <= 0 || g_vp.vpH <= 0) {
        *outX = cx;
        *outY = cy;
        return;
    }
    int lx = MulDiv(cx - g_vp.vpX, kLogicalW, g_vp.vpW);
    int ly = MulDiv(cy - g_vp.vpY, kLogicalH, g_vp.vpH);
    *outX = ClampInt(lx, 0, kLogicalW - 1);
    *outY = ClampInt(ly, 0, kLogicalH - 1);
}

void LogicalToClient(float lx, float ly, float& outCx, float& outCy) {
    outCx = static_cast<float>(g_vp.vpX) + lx * (static_cast<float>(g_vp.vpW) / static_cast<float>(kLogicalW));
    outCy = static_cast<float>(g_vp.vpY) + ly * (static_cast<float>(g_vp.vpH) / static_cast<float>(kLogicalH));
}

void ApplyDisplayGeometry(HWND hwnd) {
    if (!hwnd) hwnd = g_st.hwndMain;
    if (!hwnd || g_st.inApply) return;
    g_st.inApply = true;

    MONITORINFO mi = {};
    mi.cbSize = sizeof(mi);
    HMONITOR hMon = MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
    if (!GetMonitorInfoW(hMon, &mi)) {
        int sw = GetSystemMetrics(SM_CXSCREEN);
        int sh = GetSystemMetrics(SM_CYSCREEN);
        mi.rcMonitor = { 0, 0, sw, sh };
        mi.rcWork    = { 0, 0, sw, sh };
    }

    if (g_cfg.borderless) {
        DWORD style = static_cast<DWORD>(GetWindowLongA(hwnd, GWL_STYLE));
        // Preserve WS_VISIBLE so startup ShowWindow timing in CA.exe is never disrupted!
        style &= ~(WS_CAPTION | WS_THICKFRAME | WS_MINIMIZEBOX | WS_MAXIMIZEBOX | WS_SYSMENU | WS_POPUP);
        style |= (WS_POPUP | WS_CLIPCHILDREN);
        SetWindowLongA(hwnd, GWL_STYLE, static_cast<LONG>(style));

        int mw = mi.rcMonitor.right - mi.rcMonitor.left;
        int mh = mi.rcMonitor.bottom - mi.rcMonitor.top;
        SetWindowPos(hwnd, HWND_TOP, mi.rcMonitor.left, mi.rcMonitor.top, mw, mh,
                     SWP_FRAMECHANGED | SWP_NOACTIVATE);
    } else {
        if (IsZoomed(hwnd)) {
            ShowWindow(hwnd, SW_RESTORE);
        }
        DWORD style = static_cast<DWORD>(GetWindowLongA(hwnd, GWL_STYLE));
        DWORD exStyle = static_cast<DWORD>(GetWindowLongA(hwnd, GWL_EXSTYLE));
        style &= ~WS_POPUP;
        style |= (WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN);
        SetWindowLongA(hwnd, GWL_STYLE, static_cast<LONG>(style));

        RECT rc = { 0, 0, g_cfg.width, g_cfg.height };
        AdjustWindowRectEx(&rc, style, FALSE, exStyle);

        int outerW = rc.right - rc.left;
        int outerH = rc.bottom - rc.top;
        int workW = mi.rcWork.right - mi.rcWork.left;
        int workH = mi.rcWork.bottom - mi.rcWork.top;
        if (outerW > workW) outerW = workW;
        if (outerH > workH) outerH = workH;

        int wx = mi.rcWork.left + (workW - outerW) / 2;
        int wy = mi.rcWork.top + (workH - outerH) / 2;
        SetWindowPos(hwnd, HWND_NOTOPMOST, wx, wy, outerW, outerH,
                     SWP_FRAMECHANGED | SWP_NOACTIVATE);
    }

    CalcViewport(hwnd);
    if (g_st.isCaExe && (g_vp.clientW != g_st.rtBackW || g_vp.clientH != g_st.rtBackH)) {
        g_st.needReset = true;
    }
    UI_InvalidatePanelTexture();
    UI_InvalidateButtonTexture();
    InvalidateRect(hwnd, nullptr, TRUE);
    g_st.inApply = false;
}

void ToggleBorderlessFullscreen() {
    g_cfg.borderless = g_cfg.borderless ? 0 : 1;
    SaveConfig();
    ApplyDisplayGeometry(g_st.hwndMain);
    UI_InvalidatePanelTexture();
}

void ResetConfigToDefault() {
    g_cfg.width = 800;
    g_cfg.height = 600;
    g_cfg.borderless = 0;
    g_cfg.keepAspect = 1;
    g_cfg.showBtn = 0;
    g_cfg.hideBtnInGame = 1;
    g_cfg.sharpMode = kSharpCas;
    g_cfg.customBtnPos = 0;
    g_cfg.btnX = 736;
    g_cfg.btnY = 4;
    SaveConfig();
    ApplyDisplayGeometry(g_st.hwndMain);
}

} // namespace poptag

// =============================================================================
// Exported Win32 __stdcall API (100% compatible with CA.exe loader & tests)
// =============================================================================
extern "C" {

__declspec(dllexport) void __stdcall CalcViewport(HWND hwnd) {
    poptag::CalcViewport(hwnd);
}

__declspec(dllexport) void __stdcall MapClientToLogical(int x, int y, int* outX, int* outY) {
    poptag::MapClientToLogical(x, y, outX, outY);
}

__declspec(dllexport) void __stdcall ApplyDisplayGeometry(HWND hwnd) {
    poptag::EnforceCleanWindowTitle(hwnd);
    poptag::ApplyDisplayGeometry(hwnd);
}

__declspec(dllexport) void __stdcall OpenSettingsDialog() {
    poptag::UI_OpenPanel();
}

__declspec(dllexport) void __stdcall OnMainWindowCreated(HWND hwnd) {
    // Enable Per-Monitor V2 DPI awareness safely outside DllMain loader lock
    poptag::EnableDpiAwarenessSafe();
    if (!hwnd) return;

    poptag::g_st.hwndMain = hwnd;
    poptag::g_hBrushBlack = static_cast<HBRUSH>(GetStockObject(BLACK_BRUSH));
    poptag::UpdateDpi(hwnd);
    poptag::LoadConfig();
    poptag::InstallRuntimeHooks();

    WNDPROC cur = reinterpret_cast<WNDPROC>(GetWindowLongA(hwnd, GWL_WNDPROC));
    if (cur != poptag::CustomWndProc) {
        poptag::g_st.origWndProc = reinterpret_cast<WNDPROC>(
            SetWindowLongA(hwnd, GWL_WNDPROC, reinterpret_cast<LONG>(poptag::CustomWndProc)));
    }

    HMENU sysMenu = GetSystemMenu(hwnd, FALSE);
    if (sysMenu) {
        AppendMenuW(sysMenu, MF_SEPARATOR, 0, nullptr);
        AppendMenuW(sysMenu, MF_STRING, poptag::kSysMenuSettingsCmd, L"显示与分辨率设置 (F10)");
    }

    poptag::EnforceCleanWindowTitle(hwnd);
    poptag::ApplyDisplayGeometry(hwnd);
}

} // extern "C"

BOOL WINAPI DllMain(HINSTANCE hinstDLL, DWORD fdwReason, LPVOID) {
    if (fdwReason == DLL_PROCESS_ATTACH) {
        // Strict loader-lock compliance: NO USER32/GDI32/D3D9 calls inside DllMain!
        poptag::g_st.hInst = hinstDLL;
        DisableThreadLibraryCalls(hinstDLL);
    }
    return TRUE;
}
