#pragma once

#define UNICODE
#define _UNICODE
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <windowsx.h>
#include <d3d9.h>
#include <stdint.h>

namespace poptag {

constexpr int kLogicalW = 800;
constexpr int kLogicalH = 600;

constexpr int kMinResW = 640;
constexpr int kMaxResW = 7680;
constexpr int kMinResH = 480;
constexpr int kMaxResH = 4320;

constexpr UINT kSysMenuSettingsCmd = 0x9F10;

enum SharpMode : int {
    kSharpCas    = 0,  // 超清锐化 (Sharp-Bilinear + Adaptive CAS, 1:1 自动直通)
    kSharpPoint  = 1,  // 像素点对点 (Nearest Neighbor)
    kSharpLinear = 2,  // 柔和双线性 (Bilinear)
};

enum GameStageId : int {
    kStageUnknown = 0,
    kStageLogin   = 1,
    kStageGame    = 11,
    kStageRoom    = 12,
    kStageShop    = 14,
};

struct ResolutionPreset {
    int width;
    int height;
    const wchar_t* label;
};

constexpr ResolutionPreset kPresets[] = {
    { 800,  600,  L"800×600"   },
    { 1024, 768,  L"1024×768"  },
    { 1280, 720,  L"1280×720"  },
    { 1280, 960,  L"1280×960"  },
    { 1440, 1080, L"1440×1080" },
    { 1600, 900,  L"1600×900"  },
    { 1920, 1080, L"1920×1080" },
    { 2560, 1440, L"2560×1440" },
};
constexpr int kPresetCount = sizeof(kPresets) / sizeof(kPresets[0]);

struct DisplayConfig {
    int configVer      = 4;
    int width          = 800;
    int height         = 600;
    int borderless     = 0;
    int keepAspect     = 1;
    int showBtn        = 0;   // 非登录界面是否额外显示右上角快捷按钮 (0=整洁模式，仅登录页显示，大厅/房间通过菜单->设置进入)
    int hideBtnInGame  = 1;
    int sharpMode      = kSharpCas;
    int customBtnPos   = 0;
    int btnX           = 736;
    int btnY           = 4;
};

struct ViewportState {
    int clientW = 800;
    int clientH = 600;
    int vpX     = 0;
    int vpY     = 0;
    int vpW     = 800;
    int vpH     = 600;
    RECT destRect = { 0, 0, 800, 600 };
};

struct RuntimeState {
    HINSTANCE hInst       = nullptr;
    HWND hwndMain         = nullptr;
    WNDPROC origWndProc   = nullptr;
    bool hooksInstalled   = false;
    bool isCaExe          = false;
    bool inApply          = false;
    bool inSizeMove       = false;
    int  sizeMoveStartW   = 0;
    int  sizeMoveStartH   = 0;
    bool needReset        = false;
    bool inScene          = false;
    bool inFadeScene      = false;
    int  dpi              = 96;
    uint32_t frameCounter = 1;

    // Native CA.exe COptionDialog ("菜单 -> 设置") live tracking
    void* optDlgPtr           = nullptr;
    RECT  optDlgRect          = { 0, 0, 0, 0 };
    int   optDlgCurTab        = 0;     // 0 = 综合, 1 = 游戏道具 (read live from COptionDialog + 0x49FC)
    uint32_t optDlgLastFrame  = 0;
    bool  optDlgVisible       = false;
    bool  optTabActive        = false; // true when our 3rd tab ("画面设置") is active inside native OptionDialog

    // CharacterSelect.dll integration (prevents double coordinate mapping & style clobbering)
    bool charSelHooked                 = false;
    WNDPROC charSelOwnerProc           = nullptr;
    bool inOuterDispatch               = false;
    LPARAM outerOrigLParam             = 0;
    UINT   outerOrigMsg                = 0;

    // UI overlay state
    bool uiPanelOpen      = false;     // Standalone PopTag panel (LoginStage button / F10)
    bool btnHover         = false;
    bool btnDown          = false;
    bool btnDragging      = false;
    POINT dragStartScreen = { 0, 0 };
    int dragStartBtnX     = 0;
    int dragStartBtnY     = 0;
    int curMouseClientX   = -1000;
    int curMouseClientY   = -1000;
    bool mouseInWindow    = false;
    bool hoverTrackActive = false;

    // D3D9 device & resources
    IDirect3DDevice9* pDev              = nullptr;
    IDirect3DTexture9* rtTex            = nullptr;
    IDirect3DSurface9* rtSurf           = nullptr;
    IDirect3DSurface9* bbSurf           = nullptr;
    IDirect3DPixelShader9* psSharp      = nullptr;
    IDirect3DStateBlock9* savedState    = nullptr;
    IDirect3DStateBlock9* optState      = nullptr;
    int rtBackW                         = 0;
    int rtBackH                         = 0;

    wchar_t iniPath[MAX_PATH] = {};
    bool iniReady             = false;
};

extern DisplayConfig g_cfg;
extern ViewportState g_vp;
extern RuntimeState  g_st;

// Helpers
int ClampInt(int v, int lo, int hi);
int GetCurrentStageId();
bool IsOptionDialogTopmost();
void ParkGameCursorOffscreen();
void SyncGameCursorToClient(int cx, int cy);
void GetEffectiveButtonLogicalRect(int& outX, int& outY, int& outW, int& outH);
bool IsButtonVisibleNow();

// Config & Geometry
void LoadConfig();
void SaveConfig();
void CalcViewport(HWND hwnd);
void MapClientToLogical(int cx, int cy, int* outX, int* outY);
void LogicalToClient(float lx, float ly, float& outCx, float& outCy);
void ApplyDisplayGeometry(HWND hwnd);
void ToggleBorderlessFullscreen();
void ResetConfigToDefault();

// D3D9 Pipeline (D3D9Pipeline.cpp)
void D3D_ReleasePoolDefault();
void D3D_ReleaseAll();
void D3D_InitResources(IDirect3DDevice9* dev);
void D3D_OnDeviceResetSuccess(IDirect3DDevice9* dev);
void D3D_BindGameRenderTarget(IDirect3DDevice9* dev);
void D3D_RenderOptionDialogHooked();
void D3D_CompositeAndEndScene();

// D3D9 Hook entries called from CA.exe patch sites
HRESULT WINAPI Hook_D3D9CreateDevice(
    IDirect3D9* d3d, UINT adapter, D3DDEVTYPE devType, HWND hFocus,
    DWORD flags, D3DPRESENT_PARAMETERS* pPP, IDirect3DDevice9** ppDev);
HRESULT WINAPI Hook_D3D9Reset(IDirect3DDevice9* dev, D3DPRESENT_PARAMETERS* pPP);
HRESULT WINAPI Hook_D3D9GetBackBuffer(
    IDirect3DDevice9* dev, UINT iSwapChain, UINT iBackBuffer,
    D3DBACKBUFFER_TYPE type, IDirect3DSurface9** ppBackBuffer);
HRESULT WINAPI Hook_D3D9GetRenderTarget(
    IDirect3DDevice9* dev, DWORD renderTargetIndex, IDirect3DSurface9** ppRenderTarget);
void* __fastcall Hook_PreBeginScene(void* renderer);
void __stdcall Hook_AfterBeginScene();
HRESULT __stdcall Hook_FadeBeginScene(IDirect3DDevice9* dev);
HRESULT __stdcall Hook_Present(IDirect3DDevice9* dev);

// Native High-DPI PopTag-styled D3D9 UI (PopTagUI.cpp)
void UI_ReleaseResources();
void UI_InvalidatePanelTexture();
void UI_InvalidateButtonTexture();
void UI_SyncEditBuffersFromConfig();
void UI_OpenPanel();
void UI_ClosePanel();
void UI_TogglePanel();
void UI_OnFrameEndSyncOptionDialog();
bool UI_HandleWindowMessage(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp, LRESULT* outResult);
bool UI_ShouldSuppressGameCursor();
void UI_RenderOptionDialogInGameRT(IDirect3DDevice9* dev);
void UI_RenderOverlay(IDirect3DDevice9* dev);

} // namespace poptag
