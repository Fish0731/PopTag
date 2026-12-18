#include "DisplaySettings.h"
#include <math.h>

namespace poptag {

namespace {

constexpr uintptr_t kAddrPDev          = 0x00A48E34;
constexpr uintptr_t kAddrPVB           = 0x00A48E40;
constexpr uintptr_t kAddrPFontOrSprite = 0x00A48E44;
constexpr uintptr_t kAddrPIB           = 0x00A48E48;
constexpr uintptr_t kAddrPresentParams = 0x00A48CC8;
constexpr uintptr_t kAddrReleaseBufs   = 0x0077E530;
constexpr uintptr_t kAddrSetupDefaults = 0x0077F9C0;

struct QuadVert {
    float x, y, z, rhw;
    DWORD color;
    float u, v;
};

// Precompiled ps_2_0 Sharp-Bilinear + Adaptive CAS upscaler
// Registers:
//   c0 = (srcW, srcH, 1/srcW, 1/srcH)
//   c1 = (scaleX, scaleY, sharpenStrength, 0)
//   s0 = 800x600 game render target texture (LINEAR, CLAMP)
static const DWORD kPsSharpCasBytecode[] = {
    0xffff0200, 0x05000051, 0xa00f0002, 0xbf000000, 0x3f000000, 0x3e800000, 0x3f800000, 0x0200001f,
    0x80000000, 0xb0030000, 0x0200001f, 0x90000000, 0xa00f0800, 0x02000001, 0x80030000, 0xa0e40000,
    0x04000004, 0x80030001, 0xb0e40000, 0x80e40000, 0xa0000002, 0x02000013, 0x80030000, 0x80e40001,
    0x03000002, 0x80030000, 0x80e40001, 0x81e40000, 0x03000002, 0x80030001, 0x80e40001, 0x81e40000,
    0x03000002, 0x80030001, 0x80e40001, 0xa0000002, 0x02000001, 0x80040000, 0xa0550002, 0x04000004,
    0x80130001, 0x80e40001, 0xa0e40001, 0x80aa0000, 0x03000002, 0x80030000, 0x80e40000, 0x80e40001,
    0x03000002, 0x80030004, 0x80e40000, 0xa0550002, 0x04000004, 0x80020001, 0x80550004, 0xa0ff0000,
    0xa1ff0000, 0x03000005, 0x80010000, 0x80000004, 0xa0aa0000, 0x03000005, 0x80020000, 0x80550004,
    0xa0ff0000, 0x02000001, 0x80010001, 0x80000000, 0x04000004, 0x80020002, 0x80550004, 0xa0ff0000,
    0xa0ff0000, 0x02000001, 0x80010002, 0x80000001, 0x04000004, 0x80010003, 0x80000004, 0xa0aa0000,
    0xa1aa0000, 0x04000004, 0x80010004, 0x80000004, 0xa0aa0000, 0xa0aa0000, 0x02000001, 0x80020004,
    0x80550000, 0x02000001, 0x80020003, 0x80550004, 0x03000042, 0x800f0001, 0x80e40001, 0xa0e40800,
    0x03000042, 0x800f0002, 0x80e40002, 0xa0e40800, 0x03000042, 0x800f0000, 0x80e40000, 0xa0e40800,
    0x03000042, 0x800f0003, 0x80e40003, 0xa0e40800, 0x03000042, 0x800f0004, 0x80e40004, 0xa0e40800,
    0x03000002, 0x80070005, 0x80e40001, 0x80e40002, 0x03000002, 0x80070005, 0x80e40003, 0x80e40005,
    0x03000002, 0x80070005, 0x80e40004, 0x80e40005, 0x04000004, 0x80070005, 0x80e40005, 0xa1aa0002,
    0x80e40000, 0x04000004, 0x80070006, 0x80e40005, 0xa0aa0001, 0x80e40000, 0x0300000a, 0x80070007,
    0x80e40004, 0x80e40003, 0x0300000b, 0x80070005, 0x80e40003, 0x80e40004, 0x0300000a, 0x80070003,
    0x80e40002, 0x80e40001, 0x0300000b, 0x80070004, 0x80e40001, 0x80e40002, 0x0300000a, 0x80070002,
    0x80e40007, 0x80e40003, 0x0300000a, 0x80070001, 0x80e40002, 0x80e40000, 0x0300000b, 0x80070002,
    0x80e40006, 0x80e40001, 0x0300000b, 0x80070003, 0x80e40004, 0x80e40005, 0x0300000b, 0x80070001,
    0x80e40000, 0x80e40003, 0x0300000a, 0x80070000, 0x80e40001, 0x80e40002, 0x02000001, 0x80080000,
    0xa0ff0002, 0x02000001, 0x800f0800, 0x80e40000, 0x0000ffff,
};

template <typename T>
inline void SafeRelease(T*& ptr) {
    if (ptr) {
        T* tmp = ptr;
        ptr = nullptr;
        tmp->Release();
    }
}

using ThiscallVoidFn = void(__thiscall*)(void*);
using ComVoidFn = HRESULT(WINAPI*)(void*);

void CallComMethodAt(void* obj, size_t vtableOffsetBytes) {
    if (!obj) return;
    void** vtbl = *reinterpret_cast<void***>(obj);
    if (!vtbl) return;
    auto fn = reinterpret_cast<ComVoidFn>(vtbl[vtableOffsetBytes / sizeof(void*)]);
    if (fn) fn(obj);
}

void CreatePoolDefaultResources(IDirect3DDevice9* dev) {
    D3D_ReleasePoolDefault();
    if (!dev) return;

    dev->GetBackBuffer(0, 0, D3DBACKBUFFER_TYPE_MONO, &g_st.bbSurf);

    // Match backbuffer format when possible, falling back cleanly to X8R8G8B8 / A8R8G8B8
    D3DFORMAT rtFmt = D3DFMT_X8R8G8B8;
    if (g_st.bbSurf) {
        D3DSURFACE_DESC desc = {};
        if (SUCCEEDED(g_st.bbSurf->GetDesc(&desc))) {
            if (desc.Format == D3DFMT_A8R8G8B8 || desc.Format == D3DFMT_X8R8G8B8 || desc.Format == D3DFMT_R5G6B5) {
                rtFmt = desc.Format;
            }
        }
    }

    HRESULT hr = dev->CreateTexture(
        kLogicalW, kLogicalH, 1, D3DUSAGE_RENDERTARGET, rtFmt, D3DPOOL_DEFAULT, &g_st.rtTex, nullptr);
    if (FAILED(hr) && rtFmt != D3DFMT_X8R8G8B8) {
        hr = dev->CreateTexture(
            kLogicalW, kLogicalH, 1, D3DUSAGE_RENDERTARGET, D3DFMT_X8R8G8B8, D3DPOOL_DEFAULT, &g_st.rtTex, nullptr);
    }
    if (SUCCEEDED(hr) && g_st.rtTex) {
        g_st.rtTex->GetSurfaceLevel(0, &g_st.rtSurf);
    }

    dev->CreateStateBlock(D3DSBT_ALL, &g_st.savedState);
    dev->CreateStateBlock(D3DSBT_ALL, &g_st.optState);
}

void RestoreFallbackDeviceState(IDirect3DDevice9* dev) {
    dev->SetPixelShader(nullptr);
    dev->SetVertexShader(nullptr);
    dev->SetTexture(0, nullptr);
    dev->SetSamplerState(0, D3DSAMP_MAGFILTER, D3DTEXF_POINT);
    dev->SetSamplerState(0, D3DSAMP_MINFILTER, D3DTEXF_POINT);
    if (g_st.isCaExe) {
        auto* pVB = *reinterpret_cast<IDirect3DVertexBuffer9**>(kAddrPVB);
        auto* pIB = *reinterpret_cast<IDirect3DIndexBuffer9**>(kAddrPIB);
        dev->SetStreamSource(0, pVB, 0, 28);
        dev->SetIndices(pIB);
    }
}

} // namespace

void D3D_ReleasePoolDefault() {
    SafeRelease(g_st.optState);
    SafeRelease(g_st.savedState);
    SafeRelease(g_st.rtSurf);
    SafeRelease(g_st.rtTex);
    SafeRelease(g_st.bbSurf);
    g_st.inScene = false;
}

void D3D_ReleaseAll() {
    D3D_ReleasePoolDefault();
    SafeRelease(g_st.psSharp);
    UI_ReleaseResources();
    g_st.pDev = nullptr;
}

void D3D_InitResources(IDirect3DDevice9* dev) {
    if (g_st.pDev && g_st.pDev != dev) {
        SafeRelease(g_st.psSharp);
        UI_ReleaseResources();
    }
    g_st.pDev = dev;
    if (!dev) return;

    CreatePoolDefaultResources(dev);
    if (!g_st.psSharp) {
        dev->CreatePixelShader(kPsSharpCasBytecode, &g_st.psSharp);
    }
}

void D3D_OnDeviceResetSuccess(IDirect3DDevice9* dev) {
    g_st.pDev = dev;
    CreatePoolDefaultResources(dev);
}

void D3D_BindGameRenderTarget(IDirect3DDevice9* dev) {
    if (!dev || !g_st.rtSurf) return;
    if (SUCCEEDED(dev->SetRenderTarget(0, g_st.rtSurf))) {
        D3DVIEWPORT9 vp = { 0, 0, static_cast<DWORD>(kLogicalW), static_cast<DWORD>(kLogicalH), 0.0f, 1.0f };
        dev->SetViewport(&vp);
        g_st.inScene = true;
    }
}

void D3D_RenderOptionDialogHooked() {
    // Only draw inside COptionDialog::Render when a higher modal (e.g. SoftKey / BlockList) is open above it,
    // so the inactive "画面设置" tab stays cleanly underneath the child modal without bleeding over it!
    // When COptionDialog itself is topmost, draw in D3D_CompositeAndEndScene so the active "画面设置" page
    // cleanly covers COptionDialog's own child widgets (buttons/checkboxes rendered after COptionDialog::Render).
    if (!g_st.inScene || !g_st.rtSurf || !g_st.optDlgVisible || g_st.uiPanelOpen) return;
    if (IsOptionDialogTopmost()) return;
    IDirect3DDevice9* dev = g_st.isCaExe
        ? *reinterpret_cast<IDirect3DDevice9**>(kAddrPDev)
        : g_st.pDev;
    if (!dev) return;

    bool captured = false;
    if (g_st.optState) {
        captured = SUCCEEDED(g_st.optState->Capture());
    }

    dev->SetRenderTarget(0, g_st.rtSurf);
    D3DVIEWPORT9 gameVp = { 0, 0, static_cast<DWORD>(kLogicalW), static_cast<DWORD>(kLogicalH), 0.0f, 1.0f };
    dev->SetViewport(&gameVp);
    dev->SetRenderState(D3DRS_ZENABLE, D3DZB_FALSE);
    dev->SetRenderState(D3DRS_ZWRITEENABLE, FALSE);
    dev->SetRenderState(D3DRS_CULLMODE, D3DCULL_NONE);
    dev->SetRenderState(D3DRS_LIGHTING, FALSE);
    dev->SetRenderState(D3DRS_SCISSORTESTENABLE, FALSE);
    dev->SetRenderState(D3DRS_FOGENABLE, FALSE);
    dev->SetRenderState(D3DRS_STENCILENABLE, FALSE);
    dev->SetRenderState(D3DRS_COLORWRITEENABLE, 0x0F);
    dev->SetTextureStageState(0, D3DTSS_TEXTURETRANSFORMFLAGS, D3DTTFF_DISABLE);
    dev->SetTextureStageState(0, D3DTSS_TEXCOORDINDEX, 0);

    UI_RenderOptionDialogInGameRT(dev);

    if (captured && g_st.optState) {
        g_st.optState->Apply();
    } else {
        RestoreFallbackDeviceState(dev);
    }
}

void D3D_CompositeAndEndScene() {
    IDirect3DDevice9* dev = g_st.isCaExe
        ? *reinterpret_cast<IDirect3DDevice9**>(kAddrPDev)
        : g_st.pDev;
    if (!dev) return;

    if (g_st.inScene && g_st.rtTex && g_st.bbSurf) {
        g_st.inScene = false;
        CalcViewport(g_st.hwndMain);

        // Capture full native CA.exe D3D9 state so our composite + overlay causes ZERO state pollution
        bool captured = false;
        if (g_st.savedState) {
            captured = SUCCEEDED(g_st.savedState->Capture());
        }

        // Sync native COptionDialog visibility (clears state cleanly on the frame after it closes)
        UI_OnFrameEndSyncOptionDialog();
        if (g_st.optDlgVisible && !g_st.uiPanelOpen && IsOptionDialogTopmost()) {
            dev->SetRenderTarget(0, g_st.rtSurf);
            D3DVIEWPORT9 gameVp = { 0, 0, static_cast<DWORD>(kLogicalW), static_cast<DWORD>(kLogicalH), 0.0f, 1.0f };
            dev->SetViewport(&gameVp);
            dev->SetRenderState(D3DRS_ZENABLE, D3DZB_FALSE);
            dev->SetRenderState(D3DRS_ZWRITEENABLE, FALSE);
            dev->SetRenderState(D3DRS_CULLMODE, D3DCULL_NONE);
            dev->SetRenderState(D3DRS_LIGHTING, FALSE);
            dev->SetRenderState(D3DRS_SCISSORTESTENABLE, FALSE);
            dev->SetRenderState(D3DRS_FOGENABLE, FALSE);
            dev->SetRenderState(D3DRS_STENCILENABLE, FALSE);
            dev->SetRenderState(D3DRS_COLORWRITEENABLE, 0x0F);
            dev->SetTextureStageState(0, D3DTSS_TEXTURETRANSFORMFLAGS, D3DTTFF_DISABLE);
            dev->SetTextureStageState(0, D3DTSS_TEXCOORDINDEX, 0);
            UI_RenderOptionDialogInGameRT(dev);
        }

        dev->SetRenderTarget(0, g_st.bbSurf);
        D3DVIEWPORT9 fullVp = {
            0, 0,
            static_cast<DWORD>(g_vp.clientW > 0 ? g_vp.clientW : kLogicalW),
            static_cast<DWORD>(g_vp.clientH > 0 ? g_vp.clientH : kLogicalH),
            0.0f, 1.0f
        };
        dev->SetViewport(&fullVp);

        if (g_vp.vpX > 0 || g_vp.vpY > 0) {
            dev->Clear(0, nullptr, D3DCLEAR_TARGET, D3DCOLOR_ARGB(255, 0, 0, 0), 1.0f, 0);
        }

        const float x0 = static_cast<float>(g_vp.vpX) - 0.5f;
        const float y0 = static_cast<float>(g_vp.vpY) - 0.5f;
        const float x1 = static_cast<float>(g_vp.vpX + g_vp.vpW) - 0.5f;
        const float y1 = static_cast<float>(g_vp.vpY + g_vp.vpH) - 0.5f;

        const QuadVert verts[4] = {
            { x0, y0, 0.0f, 1.0f, 0xFFFFFFFF, 0.0f, 0.0f },
            { x1, y0, 0.0f, 1.0f, 0xFFFFFFFF, 1.0f, 0.0f },
            { x1, y1, 0.0f, 1.0f, 0xFFFFFFFF, 1.0f, 1.0f },
            { x0, y1, 0.0f, 1.0f, 0xFFFFFFFF, 0.0f, 1.0f },
        };

        dev->SetVertexShader(nullptr);
        dev->SetFVF(D3DFVF_XYZRHW | D3DFVF_DIFFUSE | D3DFVF_TEX1);
        dev->SetRenderState(D3DRS_ALPHABLENDENABLE, FALSE);
        dev->SetRenderState(D3DRS_ALPHATESTENABLE, FALSE);
        dev->SetRenderState(D3DRS_ZENABLE, D3DZB_FALSE);
        dev->SetRenderState(D3DRS_ZWRITEENABLE, FALSE);
        dev->SetRenderState(D3DRS_CULLMODE, D3DCULL_NONE);
        dev->SetRenderState(D3DRS_LIGHTING, FALSE);
        dev->SetRenderState(D3DRS_SCISSORTESTENABLE, FALSE);
        dev->SetRenderState(D3DRS_FOGENABLE, FALSE);
        dev->SetRenderState(D3DRS_STENCILENABLE, FALSE);
        dev->SetRenderState(D3DRS_COLORWRITEENABLE, 0x0F);
        dev->SetTextureStageState(0, D3DTSS_TEXTURETRANSFORMFLAGS, D3DTTFF_DISABLE);
        dev->SetTextureStageState(0, D3DTSS_TEXCOORDINDEX, 0);
        dev->SetTexture(0, g_st.rtTex);
        dev->SetSamplerState(0, D3DSAMP_ADDRESSU, D3DTADDRESS_CLAMP);
        dev->SetSamplerState(0, D3DSAMP_ADDRESSV, D3DTADDRESS_CLAMP);
        dev->SetSamplerState(0, D3DSAMP_MIPFILTER, D3DTEXF_NONE);

        const bool is1to1 = (g_vp.vpW == kLogicalW && g_vp.vpH == kLogicalH);

        if (is1to1 || g_cfg.sharpMode == kSharpPoint) {
            // Native 1:1 bypasses CAS sharpening so 800x600 stays 100% pixel-identical without ringing
            dev->SetPixelShader(nullptr);
            dev->SetSamplerState(0, D3DSAMP_MAGFILTER, D3DTEXF_POINT);
            dev->SetSamplerState(0, D3DSAMP_MINFILTER, D3DTEXF_POINT);
            dev->SetTextureStageState(0, D3DTSS_COLOROP, D3DTOP_SELECTARG1);
            dev->SetTextureStageState(0, D3DTSS_COLORARG1, D3DTA_TEXTURE);
            dev->SetTextureStageState(0, D3DTSS_ALPHAOP, D3DTOP_DISABLE);
        } else if (g_cfg.sharpMode == kSharpCas && g_st.psSharp) {
            const float sx = static_cast<float>(g_vp.vpW) / static_cast<float>(kLogicalW);
            const float sy = static_cast<float>(g_vp.vpH) / static_cast<float>(kLogicalH);
            const float minScale = sx < sy ? sx : sy;
            // Adaptive sharpen: gentle at modest scales, crisp at 1080p/2K/4K, zero when downscaling
            float sharpen = 0.0f;
            if (minScale > 1.05f) {
                sharpen = (minScale < 1.35f) ? 0.25f : 0.42f;
            }
            const float c[8] = {
                static_cast<float>(kLogicalW),
                static_cast<float>(kLogicalH),
                1.0f / static_cast<float>(kLogicalW),
                1.0f / static_cast<float>(kLogicalH),
                sx,
                sy,
                sharpen,
                0.0f,
            };
            dev->SetSamplerState(0, D3DSAMP_MAGFILTER, D3DTEXF_LINEAR);
            dev->SetSamplerState(0, D3DSAMP_MINFILTER, D3DTEXF_LINEAR);
            dev->SetPixelShaderConstantF(0, c, 2);
            dev->SetPixelShader(g_st.psSharp);
        } else {
            dev->SetPixelShader(nullptr);
            dev->SetSamplerState(0, D3DSAMP_MAGFILTER, D3DTEXF_LINEAR);
            dev->SetSamplerState(0, D3DSAMP_MINFILTER, D3DTEXF_LINEAR);
            dev->SetTextureStageState(0, D3DTSS_COLOROP, D3DTOP_SELECTARG1);
            dev->SetTextureStageState(0, D3DTSS_COLORARG1, D3DTA_TEXTURE);
            dev->SetTextureStageState(0, D3DTSS_ALPHAOP, D3DTOP_DISABLE);
        }

        dev->DrawPrimitiveUP(D3DPT_TRIANGLEFAN, 2, verts, sizeof(QuadVert));
        dev->SetPixelShader(nullptr);

        // Render high-DPI native PopTag-styled embedded button, standalone settings panel & crisp cursor on BackBuffer
        UI_RenderOverlay(dev);
        g_st.inFadeScene = false;

        ++g_st.frameCounter;
        if (g_st.frameCounter == 0) g_st.frameCounter = 1;

        if (captured && g_st.savedState) {
            g_st.savedState->Apply();
        } else {
            RestoreFallbackDeviceState(dev);
        }
    }

    dev->EndScene();
}

HRESULT WINAPI Hook_D3D9CreateDevice(
    IDirect3D9* d3d, UINT adapter, D3DDEVTYPE devType, HWND hFocus,
    DWORD flags, D3DPRESENT_PARAMETERS* pPP, IDirect3DDevice9** ppDev)
{
    // Re-apply saved display geometry right before CreateDevice so CA.exe's startup 800x600 resize
    // never overrides the user's saved resolution or borderless fullscreen preference!
    if (g_st.hwndMain && (g_cfg.borderless || g_cfg.width != kLogicalW || g_cfg.height != kLogicalH)) {
        ApplyDisplayGeometry(g_st.hwndMain);
    }
    CalcViewport(g_st.hwndMain);
    if (pPP && pPP->Windowed && g_vp.clientW > 0 && g_vp.clientH > 0) {
        pPP->BackBufferWidth = static_cast<UINT>(g_vp.clientW);
        pPP->BackBufferHeight = static_cast<UINT>(g_vp.clientH);
    }

    HRESULT hr = d3d->CreateDevice(adapter, devType, hFocus, flags, pPP, ppDev);
    if (SUCCEEDED(hr) && ppDev && *ppDev) {
        g_st.rtBackW = g_vp.clientW;
        g_st.rtBackH = g_vp.clientH;
        g_st.needReset = false;
        D3D_InitResources(*ppDev);
    }
    return hr;
}

HRESULT WINAPI Hook_D3D9Reset(IDirect3DDevice9* dev, D3DPRESENT_PARAMETERS* pPP) {
    D3D_ReleasePoolDefault();
    CalcViewport(g_st.hwndMain);

    if (pPP && pPP->Windowed && g_vp.clientW > 0 && g_vp.clientH > 0) {
        pPP->BackBufferWidth = static_cast<UINT>(g_vp.clientW);
        pPP->BackBufferHeight = static_cast<UINT>(g_vp.clientH);
    }

    HRESULT hr = dev->Reset(pPP);
    if (SUCCEEDED(hr)) {
        g_st.rtBackW = g_vp.clientW;
        g_st.rtBackH = g_vp.clientH;
        g_st.needReset = false;
        D3D_OnDeviceResetSuccess(dev);
    }
    return hr;
}

HRESULT WINAPI Hook_D3D9GetBackBuffer(
    IDirect3DDevice9* dev, UINT iSwapChain, UINT iBackBuffer,
    D3DBACKBUFFER_TYPE type, IDirect3DSurface9** ppBackBuffer)
{
    if (!dev || !ppBackBuffer) return D3DERR_INVALIDCALL;
    // Redirect CA.exe screen-fade / snapshot / capture calls to our clean 800x600 logical RT
    // instead of the scaled/pillarboxed physical BackBuffer, preventing zoomed-in corner flashes!
    if (iSwapChain == 0 && iBackBuffer == 0 && g_st.rtSurf) {
        g_st.rtSurf->AddRef();
        *ppBackBuffer = g_st.rtSurf;
        return D3D_OK;
    }
    return dev->GetBackBuffer(iSwapChain, iBackBuffer, type, ppBackBuffer);
}

HRESULT WINAPI Hook_D3D9GetRenderTarget(
    IDirect3DDevice9* dev, DWORD renderTargetIndex, IDirect3DSurface9** ppRenderTarget)
{
    if (!dev || !ppRenderTarget) return D3DERR_INVALIDCALL;
    if (renderTargetIndex == 0 && g_st.rtSurf) {
        g_st.rtSurf->AddRef();
        *ppRenderTarget = g_st.rtSurf;
        return D3D_OK;
    }
    return dev->GetRenderTarget(renderTargetIndex, ppRenderTarget);
}

void* __fastcall Hook_PreBeginScene(void* renderer) {
    auto* pDev = *reinterpret_cast<IDirect3DDevice9**>(kAddrPDev);
    if (!pDev) return nullptr;

    if (!g_st.needReset || g_st.inSizeMove) {
        return pDev;
    }

    auto* pPP = reinterpret_cast<D3DPRESENT_PARAMETERS*>(kAddrPresentParams);
    if (!pPP->Windowed) {
        g_st.needReset = false;
        return pDev;
    }

    if (g_st.hwndMain && IsIconic(g_st.hwndMain)) {
        return pDev;
    }

    RECT rc = {};
    if (!g_st.hwndMain || !GetClientRect(g_st.hwndMain, &rc) || rc.right <= 0 || rc.bottom <= 0) {
        return pDev;
    }

    // Check cooperative level before tearing down CA.exe's vertex buffer!
    HRESULT coop = pDev->TestCooperativeLevel();
    if (coop == D3DERR_DEVICELOST) {
        // Device is temporarily lost (e.g. UAC / lock screen); let CA.exe handle recovery safely
        return nullptr;
    }

    // Release CA.exe's D3DPOOL_DEFAULT vertex buffer & D3DX font/sprite before Reset
    reinterpret_cast<ThiscallVoidFn>(kAddrReleaseBufs)(renderer);
    void* pFontObj = *reinterpret_cast<void**>(kAddrPFontOrSprite);
    if (pFontObj) {
        CallComMethodAt(pFontObj, 0x48); // OnLostDevice()
    }

    HRESULT hr = Hook_D3D9Reset(pDev, pPP);
    if (SUCCEEDED(hr)) {
        pFontObj = *reinterpret_cast<void**>(kAddrPFontOrSprite);
        if (pFontObj) {
            CallComMethodAt(pFontObj, 0x4C); // OnResetDevice()
        }
        reinterpret_cast<ThiscallVoidFn>(kAddrSetupDefaults)(renderer);
        g_st.needReset = false;
        return pDev;
    }

    // Reset failed: mark renderer as device-lost and return nullptr so BeginScene safely skips this frame
    // instead of dereferencing the released g_pVB!
    *reinterpret_cast<DWORD*>(reinterpret_cast<char*>(renderer) + 0x60) = 1;
    return nullptr;
}

void __stdcall Hook_AfterBeginScene() {
    auto* pDev = *reinterpret_cast<IDirect3DDevice9**>(kAddrPDev);
    D3D_BindGameRenderTarget(pDev);
}

HRESULT __stdcall Hook_FadeBeginScene(IDirect3DDevice9* dev) {
    if (!dev) return E_FAIL;
    HRESULT hr = dev->BeginScene();
    if (SUCCEEDED(hr)) {
        g_st.inFadeScene = true;
        D3D_BindGameRenderTarget(dev);
    }
    return hr;
}

HRESULT __stdcall Hook_Present(IDirect3DDevice9* dev) {
    if (!dev) return E_FAIL;
    CalcViewport(g_st.hwndMain);
    if (g_st.rtTex && g_st.bbSurf) {
        return dev->Present(nullptr, nullptr, nullptr, nullptr);
    }
    if (g_vp.vpX > 0 || g_vp.vpY > 0) {
        return dev->Present(nullptr, &g_vp.destRect, nullptr, nullptr);
    }
    return dev->Present(nullptr, nullptr, nullptr, nullptr);
}

} // namespace poptag
