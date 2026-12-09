#define UNICODE
#define _UNICODE
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <windowsx.h>
#include <stdint.h>

enum { WIDTH=313, HEIGHT=239, GRID_X=4, GRID_Y=61, CELL_W=72, CELL_H=49, GRID_W=288, GRID_H=147, BAR_X=294, TAB_Y=210 };
typedef struct { int role; int category; const WCHAR *name; } Character;
static const Character characters[]={
    {13,0,L"随机人物"},{0,1,L"皮蛋"},{1,1,L"黑妞"},{2,1,L"小强"},
    {3,1,L"葱头"},{4,1,L"蓝蓝"},{5,1,L"宝宝"},{6,1,L"小乖"},
    {7,1,L"胖墩"},{8,1,L"月野兔"},{9,1,L"小忽"},{19,1,L"雷"},
    {26,1,L"露西"},{17,2,L"超级小强"},{18,2,L"超级黑妞"},{14,2,L"皮蛋超人"},
    {16,2,L"洋葱妹妹"},{10,2,L"蓝妹妹"},{11,2,L"墩小爷"},
    {29,3,L"超级洋葱妹妹"},{24,3,L"超级蓝妹妹"},{31,3,L"超级宝宝"},{12,3,L"超级小乖"},
    {15,3,L"超级月野兔"},{25,3,L"超级小忽"},{27,3,L"超级雷"},{28,3,L"超级露西"}
};
enum { CHARACTER_COUNT=sizeof(characters)/sizeof(characters[0]) };
static HINSTANCE instance;
static HWND owner, panel;
static WNDPROC original_owner_proc;
static LONG_PTR original_owner_style;
static void *room_stage;
static void *shop_stage, *profile_dialog;
static int context, remembered[2]={-1,-1};
static BOOL popup_open;
static BOOL chooser_pressed, room_ready;
static int native_modal_depth;
static int cursor_increments;
static HCURSOR game_cursor;
static int columns=4, rows=3, grid_x=GRID_X, grid_y=GRID_Y, cell_w=CELL_W, cell_h=CELL_H;
static int logical_width=WIDTH, logical_height=HEIGHT, bar_x=BAR_X, tab_y=TAB_Y;
static int anchor_x=480, anchor_y=35, has_banner=1;
static BOOL ending, destroying;
static int category, first_row, hover=-1, drag_offset=-1, player_index, chosen=6, width=WIDTH, height=HEIGHT;
static uint32_t favorites;
// The 2010 item-filter cache has eight entries. Standalone newer families use
// the neutral Uni filter there; their real model identity remains separate.
static const int base_roles[32]={0,1,2,3,4,5,6,7,6,6,4,7,6,13,0,6,5,2,1,6,6,6,6,6,4,6,6,6,6,5,6,5};
static HBITMAP background, modal_background, cells[CHARACTER_COUNT][3], banners[CHARACTER_COUNT], modal_headers[CHARACTER_COUNT], tabs[5][2], modal_tabs[5][2], arrow_up, arrow_down, thumb;
static int last_picked=-1;
static const WCHAR *settings=L".\\localization\\national-selector\\favorites.ini";

#ifndef PANEL_TESTING
static PVOID exception_recorder;
static void NoteLifecycle(const char *line) {
    HANDLE file=CreateFileA("../logs/selector-lifecycle.log",FILE_APPEND_DATA,FILE_SHARE_READ,NULL,OPEN_ALWAYS,FILE_ATTRIBUTE_NORMAL,NULL);
    if(file!=INVALID_HANDLE_VALUE) {DWORD n;WriteFile(file,line,lstrlenA(line),&n,NULL);CloseHandle(file);}
}
static LONG CALLBACK RecordSelectorFault(EXCEPTION_POINTERS *fault) {
    DWORD code=fault->ExceptionRecord->ExceptionCode;
    if(code!=0xc0000005 && code!=0xc0000409 && code!=0xc000001d && code!=0xc00000fd && code!=0xe06d7363 && code!=0x40000015) return EXCEPTION_CONTINUE_SEARCH;
    static LONG count; if(InterlockedIncrement(&count)>12) return EXCEPTION_CONTINUE_SEARCH;
    CONTEXT *r=fault->ContextRecord;
    DWORD record[52]={0x53454c33,GetTickCount(),code,r->Eip,r->Esp,r->Ebp,r->Eax,r->Ebx,r->Ecx,r->Edx,r->Esi,r->Edi,(DWORD)instance,context,(DWORD)room_stage,ending,native_modal_depth};
    for(DWORD i=0;i<3 && i<fault->ExceptionRecord->NumberParameters;i++) record[17+i]=(DWORD)fault->ExceptionRecord->ExceptionInformation[i];
    MEMORY_BASIC_INFORMATION mem;
    if(VirtualQuery((LPCVOID)r->Esp,&mem,sizeof(mem)) && mem.State==MEM_COMMIT && !(mem.Protect&(PAGE_NOACCESS|PAGE_GUARD))) {
        SIZE_T end=(SIZE_T)mem.BaseAddress+mem.RegionSize;
        for(int i=0;i<32 && (SIZE_T)r->Esp+4*(i+1)<=end;i++) record[20+i]=((DWORD*)r->Esp)[i];
    }
    HANDLE file=CreateFileA("../logs/selector-native-exceptions.bin",FILE_APPEND_DATA,FILE_SHARE_READ,NULL,OPEN_ALWAYS,FILE_ATTRIBUTE_NORMAL,NULL);
    if(file!=INVALID_HANDLE_VALUE){DWORD n;WriteFile(file,record,sizeof(record),&n,NULL);CloseHandle(file);}
    if(code==0xc0000005) {
        /* Passive snapshot of the faulting effect, including its vtable and
           model pointer. Never change exception handling or resume execution. */
        DWORD header[6]={0x53454131,record[1],r->Eip,r->Ecx,r->Esi,r->Edi};
        BYTE objects[3][256]={{0}};
        DWORD addresses[3]={r->Ecx,r->Esi,r->Edi};
        SIZE_T got=0;
        for(int i=0;i<3;i++)
            ReadProcessMemory(GetCurrentProcess(),(LPCVOID)addresses[i],objects[i],256,&got);
        file=CreateFileA("../logs/selector-native-access.bin",FILE_APPEND_DATA,FILE_SHARE_READ,NULL,OPEN_ALWAYS,FILE_ATTRIBUTE_NORMAL,NULL);
        if(file!=INVALID_HANDLE_VALUE) {
            DWORD n;
            WriteFile(file,header,sizeof(header),&n,NULL);
            WriteFile(file,objects,sizeof(objects),&n,NULL);
            CloseHandle(file);
        }
    }
    /* Keep the deeper throw site and CAppException payload: the first 128
       stack bytes end inside RaiseException and cannot identify missing data.
       ReadProcessMemory fails safely for stale/non-pointer exception fields. */
    if(code==0xe06d7363 && fault->ExceptionRecord->NumberParameters>=3) {
        DWORD detail[10]={0x53454431,GetTickCount(),code,r->Eip,r->Esp,
            record[18],record[19],1024,128,128};
        BYTE stack[1024]={0},object[128]={0},pointed[32][128]={{0}};
        SIZE_T got=0;
        ReadProcessMemory(GetCurrentProcess(),(LPCVOID)r->Esp,stack,sizeof(stack),&got);
        ReadProcessMemory(GetCurrentProcess(),(LPCVOID)record[18],object,sizeof(object),&got);
        for(int i=0;i<32;i++) {
            DWORD address=((DWORD*)object)[i];
            if(address>=0x10000 && address<0x7fff0000)
                ReadProcessMemory(GetCurrentProcess(),(LPCVOID)address,pointed[i],128,&got);
        }
        file=CreateFileA("../logs/selector-native-detail.bin",FILE_APPEND_DATA,FILE_SHARE_READ,NULL,OPEN_ALWAYS,FILE_ATTRIBUTE_NORMAL,NULL);
        if(file!=INVALID_HANDLE_VALUE) {
            DWORD n;
            WriteFile(file,detail,sizeof(detail),&n,NULL);
            WriteFile(file,stack,sizeof(stack),&n,NULL);
            WriteFile(file,object,sizeof(object),&n,NULL);
            WriteFile(file,pointed,sizeof(pointed),&n,NULL);
            CloseHandle(file);
        }
    }
    return EXCEPTION_CONTINUE_SEARCH;
}
static void EnsureSelectorRecorder(void) {
    if(!exception_recorder) exception_recorder=AddVectoredExceptionHandler(1,RecordSelectorFault);
}
#else
static void NoteLifecycle(const char *line) {(void)line;}
static void EnsureSelectorRecorder(void) {}
#endif
static int Clamp(int n,int a,int b) { return n<a ? a : n>b ? b : n; }
static int IndexOfRole(int role) {
    for(int i=0;i<CHARACTER_COUNT;i++) if(characters[i].role==role) return i;
    return -1;
}
static BOOL Included(int index,int filter) {
    if((context==2 || context==3) && characters[index].role==13) return FALSE;
    if(filter==4) return (favorites & (1u<<characters[index].role))!=0;
    return filter==0 || characters[index].category==filter;
}
static int FilteredIndex(int index,int filter) {
    if(index<0) return -1;
    for(int i=0;i<CHARACTER_COUNT;i++) if(Included(i,filter) && index--==0) return i;
    return -1;
}
static int Count(int filter) {
    int count=0;
    for(int i=0;i<CHARACTER_COUNT;i++) count+=Included(i,filter);
    return count;
}
static int GridHeight(void) { return rows*cell_h; }
static int LastRow(void) { int total=(Count(category)+columns-1)/columns; return total>rows ? total-rows : 0; }
static int ThumbHeight(void) {
    int total=(Count(category)+columns-1)/columns, track=GridHeight()-28;
    return total>rows ? Clamp(track*rows/total,20,track) : track;
}
static int ThumbTop(void) {
    return grid_y+14+(LastRow() ? first_row*(GridHeight()-28-ThumbHeight())/LastRow() : 0);
}
static int Hit(int x,int y) {
    if(x<grid_x || x>=grid_x+columns*cell_w || y<grid_y || y>=grid_y+GridHeight()) return -1;
    return FilteredIndex(first_row*columns+((y-grid_y)/cell_h)*columns+(x-grid_x)/cell_w,category);
}
static int TabAt(int x,int y) {
    if(y<tab_y || y>=tab_y+(context==1 ? 24 : 31)) return -1;
    int origin=context==1 ? 6 : 96,step=context==1 ? (logical_width-12)/5 : 85;
    for(int i=0;i<5;i++) if(x>=origin+i*step && x<origin+(i+1)*step) return i;
    return -1;
}
static void ConfigureLayout(int kind) {
    context=kind; columns=4; rows=3; grid_x=4; grid_y=61; cell_w=72; cell_h=49;
    logical_width=313; logical_height=239; bar_x=294; tab_y=210; anchor_x=480; anchor_y=35; has_banner=1;
    if(kind==2 || kind==3) {
        columns=5; rows=4; grid_x=49; grid_y=188; cell_w=94; cell_h=65;
        logical_width=580; logical_height=555; bar_x=522; tab_y=458;
        anchor_x=110; anchor_y=22; has_banner=1;
    }
    popup_open=kind==1;
    first_row=0; hover=-1; drag_offset=-1;
}
#ifndef PANEL_TESTING
typedef int (__attribute__((thiscall)) *RoomSlotFn)(void *,int);
typedef unsigned char (__attribute__((thiscall)) *CurrentCharacterFn)(void *,int);
typedef void (__attribute__((thiscall)) *SelectCharacterFn)(void *,int,int);
typedef void (__attribute__((thiscall)) *EnableButtonFn)(void *,int);
typedef void (__attribute__((thiscall)) *SlotDataFn)(void *,int,void *);
typedef void (__attribute__((thiscall)) *PreviewFn)(void *,int,int);
typedef void (__attribute__((thiscall)) *SyncChoiceFn)(void *);
typedef int (__attribute__((thiscall)) *BaseRoleFn)(void *,int);
static int BaseRole(int role) {
    return role>=0 && role<32 ? base_roles[role] : 6;
}
static int RoomSlot(int player) {
    void *manager=*(void**)0x993c44;
    return manager ? ((RoomSlotFn)0x687ca5)(manager,player) : -1;
}
static int CurrentCharacter(int player) {
    if(player<0 || player>1) return 6;
    if(context==1 && room_stage) {
        int slot=RoomSlot(player);
        if(slot>=0 && slot<8) {
            unsigned char data[4]={0};
            ((SlotDataFn)0x687914)(*(void**)0x993c44,slot,data);
            int role=data[1]&63;
            if(IndexOfRole(role)>=0) { remembered[player]=role; return role; }
        }
    }
    if(IndexOfRole(remembered[player])>=0) return remembered[player];
    void *manager=*(void**)0x993e70;
    return manager ? ((CurrentCharacterFn)0x6e50f0)(manager,player) : 6;
}
static void DisableLegacyButtons(void) {
    if(context==1 && room_stage) {
        for(int i=0;i<8;i++) ((EnableButtonFn)0x79e321)((char*)room_stage+0x364c+i*0x218,0);
        ((EnableButtonFn)0x79e321)((char*)room_stage+0x470c,0);
    }
}
static BOOL SelectRole(int role) {
    if(ending || player_index<0 || player_index>1) return FALSE;
    if(context!=1 && role==13) return FALSE;
    if(context==1) {
        if(!room_stage || *(int*)((char*)room_stage+0x2f78)!=0 || RoomSlot(player_index)<0) return FALSE;
        ((SelectCharacterFn)0x51c724)(room_stage,player_index,role);
    } else if(context==2 && shop_stage) {
        int player=*(int*)((char*)shop_stage+0x7b38);
        if(player<0 || player>1) return FALSE;
        player_index=player;
        // Keep the old eight-character item filters on the base role; only the
        // selected appearance is extended to the supported native model IDs.
        // Publish the pending identity before native base-filter callbacks.
        // Their refresh must see the new model on the very first confirmation.
        remembered[player]=role;
        ((EnableButtonFn)0x5cea57)(shop_stage,BaseRole(role));
        ((SelectCharacterFn)0x6e4bab)(*(void**)0x993e70,player,role);
        ((PreviewFn)0x5ce3d4)(shop_stage,role,*(int*)((char*)shop_stage+0x2f60));
    } else if(context==3 && profile_dialog) {
        int player=*(int*)((char*)profile_dialog+0x19360);
        if(player<0 || player>1) return FALSE;
        player_index=player;
        remembered[player]=role;
        ((EnableButtonFn)0x5e0764)(profile_dialog,role);
    } else return FALSE;
    remembered[player_index]=role;
    if(context==2 || context==3) {
        void *main=*(void**)0x993ccc;
        void *stage=main ? *(void**)((char*)main+0xb8) : NULL;
        if(stage) ((SyncChoiceFn)0x4f881e)(stage);
    }
    return TRUE;
}
#else
static int test_current[2]={6,5};
static BOOL test_two_players;
static int RoomSlot(int player) { return player==0 || (player==1 && test_two_players) ? player : -1; }
static int CurrentCharacter(int player) { return test_current[player]; }
static void DisableLegacyButtons(void) {}
static BOOL SelectRole(int role) { test_current[player_index]=role; remembered[player_index]=role; return TRUE; }
#endif
// Room art is submitted to the native renderer in the room's paint callback.
// No visible OS child window participates, so native fades and the native
// game cursor cover it exactly as they cover every other room element.
static int native_room_frames;
#ifndef PANEL_TESTING
static void *native_room_background,*native_room_cells[CHARACTER_COUNT][3];
static void *native_room_banners[CHARACTER_COUNT],*native_room_tabs[5][2];
static void *native_room_up,*native_room_down,*native_room_thumbs[120];
static int native_room_loaded;
typedef void* (__attribute__((thiscall)) *LoadNativeSpriteFn)(void*,const char*,int,int,int);
typedef void (__attribute__((stdcall)) *DrawNativeSpriteFn)(int,int,void*,int,int);
static void *LoadNativeRoomSprite(const char *stem,int role) {
    char name[128];
    if(role<0) wsprintfA(name,"LocalSelectorRoom/%s",stem);
    else wsprintfA(name,"LocalSelectorRoom/%s-%02d",stem,role);
    void *manager=*(void**)0xa37944;
    return manager ? ((LoadNativeSpriteFn)0x75ec60)(manager,name,0,0,0) : NULL;
}
static void NativeRoomSprite(void *sprite,int x,int y) {
    if(sprite) ((DrawNativeSpriteFn)0x75e150)(anchor_x+x,anchor_y+y,sprite,0,0xff);
}
static BOOL LoadNativeRoomArt(void) {
    if(native_room_loaded) return native_room_loaded>0;
    if(!*(void**)0xa37944 || !*(void**)0xa37940) return FALSE;
    native_room_loaded=-1;
    native_room_background=LoadNativeRoomSprite("panel-background",-1);
    if(!native_room_background) return FALSE;
    for(int i=0;i<CHARACTER_COUNT;i++) {
        const char *states[]={"cell","cell-hover","cell-selected"};
        for(int j=0;j<3;j++) {
            native_room_cells[i][j]=LoadNativeRoomSprite(states[j],characters[i].role);
            if(!native_room_cells[i][j]) return FALSE;
        }
        native_room_banners[i]=LoadNativeRoomSprite("banner",characters[i].role);
        if(!native_room_banners[i]) return FALSE;
    }
    for(int i=0;i<5;i++) for(int j=0;j<2;j++) {
        native_room_tabs[i][j]=LoadNativeRoomSprite(j ? "tab-selected" : "tab",i);
        if(!native_room_tabs[i][j]) return FALSE;
    }
    native_room_up=LoadNativeRoomSprite("panel-up",-1);native_room_down=LoadNativeRoomSprite("panel-down",-1);
    if(!native_room_up || !native_room_down) return FALSE;
    for(int i=20;i<120;i++) { char name[64];wsprintfA(name,"panel-thumb@%d",i);
        native_room_thumbs[i]=LoadNativeRoomSprite(name,-1);if(!native_room_thumbs[i]) return FALSE;
    }
    native_room_loaded=1;return TRUE;
}
#endif
static void DrawNativeRoom(void) {
    native_room_frames++;
#ifndef PANEL_TESTING
    BOOL loaded=LoadNativeRoomArt();
    static BOOL recorded=FALSE;
    if(!recorded) {
        const char *ok="Native room selector: 221 sprites loaded; drawing on game backbuffer.\r\n";
        const char *bad="Native room selector: native sprite loading failed.\r\n";
        const char *line=loaded ? ok : bad;
        HANDLE file=CreateFileA("../logs/native-room-selector.log",GENERIC_WRITE,FILE_SHARE_READ,NULL,CREATE_ALWAYS,FILE_ATTRIBUTE_NORMAL,NULL);
        if(file!=INVALID_HANDLE_VALUE) { DWORD written;WriteFile(file,line,lstrlenA(line),&written,NULL);CloseHandle(file); }
        recorded=TRUE;
    }
    if(!loaded) return;
    NativeRoomSprite(native_room_background,0,0);
    int current=IndexOfRole(chosen);if(current<0)current=7;
    NativeRoomSprite(native_room_banners[current],5,4);
    for(int i=0;i<columns*rows;i++) {
        int index=FilteredIndex(first_row*columns+i,category);if(index<0)continue;
        int state=characters[index].role==chosen ? 2 : index==hover ? 1 : 0;
        NativeRoomSprite(native_room_cells[index][state],grid_x+(i%columns)*cell_w,grid_y+(i/columns)*cell_h);
    }
    NativeRoomSprite(native_room_up,bar_x,grid_y);
    NativeRoomSprite(native_room_down,bar_x,grid_y+GridHeight()-14);
    NativeRoomSprite(native_room_thumbs[Clamp(ThumbHeight(),20,119)],bar_x+1,ThumbTop());
    for(int i=0;i<5;i++) NativeRoomSprite(native_room_tabs[i][i==category],6+i*60,tab_y);
#endif
}
#ifdef NATIVE_BINDING_TESTING
__declspec(dllexport) int VerifyNativeRoomBinding(void) {
    ConfigureLayout(1); chosen=6;category=0;first_row=0;hover=-1;
    for(int i=0;i<10;i++) DrawNativeRoom();
    return native_room_loaded==1 && native_room_frames==10;
}
#endif
static void Refresh(void) { if(panel) InvalidateRect(panel,NULL,FALSE); }
static void ScrollTo(int row) {
    int next=Clamp(row,0,LastRow());
    if(next!=first_row) { first_row=next; hover=-1; Refresh(); }
}
static HBITMAP LoadBitmapFile(const WCHAR *kind,int role) {
    WCHAR filename[160];
    if(role<0) wsprintfW(filename,L"localization/national-selector/%s.bmp",kind);
    else wsprintfW(filename,L"localization/national-selector/%s-%02d.bmp",kind,role);
    return (HBITMAP)LoadImageW(NULL,filename,IMAGE_BITMAP,0,0,LR_LOADFROMFILE|LR_CREATEDIBSECTION);
}
static void FreeArt(void) {
    HBITMAP *fixed[]={&background,&modal_background,&arrow_up,&arrow_down,&thumb};
    for(unsigned i=0;i<sizeof(fixed)/sizeof(fixed[0]);i++) if(*fixed[i]) { DeleteObject(*fixed[i]); *fixed[i]=NULL; }
    for(int i=0;i<CHARACTER_COUNT;i++) {
        for(int state=0;state<3;state++) if(cells[i][state]) { DeleteObject(cells[i][state]); cells[i][state]=NULL; }
        if(banners[i]) { DeleteObject(banners[i]); banners[i]=NULL; }
        if(modal_headers[i]) { DeleteObject(modal_headers[i]); modal_headers[i]=NULL; }
    }
    for(int i=0;i<5;i++) for(int state=0;state<2;state++)
        if(tabs[i][state]) { DeleteObject(tabs[i][state]); tabs[i][state]=NULL; }
    for(int i=0;i<5;i++) for(int state=0;state<2;state++)
        if(modal_tabs[i][state]) { DeleteObject(modal_tabs[i][state]); modal_tabs[i][state]=NULL; }
}
static BOOL LoadArt(void) {
    // The registered window class also owns this reference. Keep one cursor
    // for the DLL lifetime rather than destroying it between room/profile views.
    if(!game_cursor) game_cursor=LoadCursorFromFileW(L"localization/national-selector/game-blue.cur");
    background=LoadBitmapFile(L"panel-background",-1);
    modal_background=LoadBitmapFile(L"modal-background",-1);
    arrow_up=LoadBitmapFile(L"panel-up",-1);
    arrow_down=LoadBitmapFile(L"panel-down",-1);
    thumb=LoadBitmapFile(L"panel-thumb",-1);
    if(!game_cursor || !background || !modal_background || !arrow_up || !arrow_down || !thumb) return FALSE;
    for(int i=0;i<CHARACTER_COUNT;i++) {
        const WCHAR *states[]={L"cell",L"cell-hover",L"cell-selected"};
        for(int state=0;state<3;state++) cells[i][state]=LoadBitmapFile(states[state],characters[i].role);
        banners[i]=LoadBitmapFile(L"banner",characters[i].role);
        modal_headers[i]=LoadBitmapFile(L"modal-header",characters[i].role);
        if(!cells[i][0] || !cells[i][1] || !cells[i][2] || !banners[i] || !modal_headers[i]) return FALSE;
    }
    for(int i=0;i<5;i++) {
        tabs[i][0]=LoadBitmapFile(L"tab",i);
        tabs[i][1]=LoadBitmapFile(L"tab-selected",i);
        modal_tabs[i][0]=LoadBitmapFile(L"modal-tab",i);
        modal_tabs[i][1]=LoadBitmapFile(L"modal-tab-selected",i);
        if(!tabs[i][0] || !tabs[i][1] || !modal_tabs[i][0] || !modal_tabs[i][1]) return FALSE;
    }
    return TRUE;
}
static void Bitmap(HDC target,HDC source,HBITMAP bitmap,int x,int y,int w,int h) {
    BITMAP info;
    if(!GetObjectW(bitmap,sizeof(info),&info)) return;
    HGDIOBJ previous=SelectObject(source,bitmap);
    StretchBlt(target,x,y,w,h,source,0,0,info.bmWidth,info.bmHeight,SRCCOPY);
    SelectObject(source,previous);
}
static void ModalHeader(HDC target,HDC source,HBITMAP bitmap) {
    if(!bitmap) return;
    const COLORREF initial=RGB(141,199,66), limit=RGB(0,165,85);
    Bitmap(target,source,bitmap,44,84,476,86);
    HGDIOBJ previous=SelectObject(source,bitmap);
    HBRUSH brush=GetStockObject(DC_BRUSH);
    for(int row=0;row<3;row++) for(int column=0;column<10;column++) {
        int x=351+column*11, y=23+row*20;
        COLORREF fill=GetPixel(source,x+4,y+6);
        if(fill!=limit && fill!=initial) continue;
        RECT inner={44+x+1,84+y+1,44+x+8,84+y+12};
        SetDCBrushColor(target,fill==limit ? initial : limit);
        FillRect(target,&inner,brush);
    }
    SelectObject(source,previous);
}
static void Reposition(void) {
    if(!panel || !IsWindow(owner)) return;
    if(IsIconic(owner)) { ShowWindow(panel,SW_HIDE); return; }
    RECT rect;
    if(!GetClientRect(owner,&rect)) return;
    int w=rect.right-rect.left, h=rect.bottom-rect.top;
    if(w<=0 || h<=0) return;
    width=logical_width*w/800; height=logical_height*h/600;
    POINT point={anchor_x*w/800,anchor_y*h/600};
    if(context!=1) {
        // Keep the original national dialog's aspect ratio, even when the
        // legacy game window stretches its 800x600 room canvas.
        int scale_x=w*10000/800,scale_y=h*10000/600;
        int scale=scale_x<scale_y ? scale_x : scale_y;
        width=logical_width*scale/10000; height=logical_height*scale/10000;
        point.x=(w-width)/2; point.y=(h-height)/2;
    }
    if(width<1) width=1;
    if(height<1) height=1;
    if(context!=1) SetWindowPos(panel,HWND_TOP,point.x,point.y,width,height,SWP_NOACTIVATE);
}
static void DestroyPanel(void);
static void RestoreCursor(void) {
    while(cursor_increments>0) { ShowCursor(FALSE); cursor_increments--; }
}
static void CloseChooser(BOOL commit) {
    if(context==1) return;
    if(commit && !SelectRole(chosen)) return;
    popup_open=FALSE; ShowWindow(panel,SW_HIDE); RestoreCursor();
    chosen=CurrentCharacter(player_index);
}
static BOOL OnChooserButton(int x,int y) {
    if(context==2) return x>=520 && x<798 && ((y>=0 && y<28) || (y>=106 && y<136));
#ifndef PANEL_TESTING
    if(context==3 && profile_dialog) {
        int px=*(int*)((char*)profile_dialog+0x30),py=*(int*)((char*)profile_dialog+0x34);
        return x>=px+14 && x<px+215 && ((y>=py+50 && y<py+90) || (y>=py+348 && y<py+388));
    }
#endif
    return FALSE;
}
static LRESULT CALLBACK PanelProc(HWND,UINT,WPARAM,LPARAM);
static LRESULT CALLBACK OwnerProc(HWND window,UINT message,WPARAM wp,LPARAM lp) {
    WNDPROC previous=original_owner_proc;
    if(message==WM_CAPTURECHANGED || message==WM_CANCELMODE) drag_offset=-1;
    if(context==1 && panel && room_ready && !ending && native_modal_depth==0) {
        RECT rect;GetClientRect(owner,&rect);
        int rw=rect.right ? rect.right : 800,rh=rect.bottom ? rect.bottom : 600;
        int px=GET_X_LPARAM(lp),py=GET_Y_LPARAM(lp);
        if(message==WM_MOUSEWHEEL) { POINT point={px,py};ScreenToClient(owner,&point);px=point.x;py=point.y; }
        int left=anchor_x*rw/800,top=anchor_y*rh/600;
        BOOL inside=px>=left && px<left+width && py>=top && py<top+height;
        if(inside || drag_offset>=0) {
            LPARAM local=MAKELPARAM(px-left,py-top);
            if(message==WM_MOUSEMOVE) PanelProc(panel,message,wp,local);
            else if(message==WM_LBUTTONDOWN || message==WM_LBUTTONUP || message==WM_RBUTTONDOWN || message==WM_RBUTTONUP || message==WM_MOUSEWHEEL) {
                PanelProc(panel,message,wp,local);return 0;
            }
        } else if(message==WM_MOUSEMOVE && hover!=-1) { hover=-1;Refresh(); }
    }
    if(context!=1 && panel) {
        if(message==WM_KEYDOWN && popup_open && (wp==VK_ESCAPE || wp==VK_RETURN)) {
            CloseChooser(wp==VK_RETURN); return 0;
        }
        // Native selection callbacks own opening/closing. Screen-coordinate
        // guesses could miss a moved/scaled profile and open the empty old list.
        if(popup_open && (message==WM_LBUTTONDOWN || message==WM_LBUTTONUP || message==WM_RBUTTONDOWN || message==WM_RBUTTONUP)) return 0;
    }
    if(message==WM_MOUSEWHEEL && panel && IsWindowVisible(panel)) {
        POINT point;
        RECT box;
        GetCursorPos(&point); GetWindowRect(panel,&box);
        if(PtInRect(&box,point)) return SendMessageW(panel,message,wp,lp);
    }
    LRESULT result=CallWindowProcW(previous,window,message,wp,lp);
    if(message==WM_MOVE || message==WM_SIZE || message==WM_WINDOWPOSCHANGED) Reposition();
    if(message==WM_ACTIVATE && panel && LOWORD(wp)!=WA_INACTIVE && !ending) Reposition();
    return result;
}
static LRESULT CALLBACK PanelProc(HWND window,UINT message,WPARAM wp,LPARAM lp) {
    int x,y;
    switch(message) {
    case WM_SETCURSOR:
        SetCursor(game_cursor);
        if(cursor_increments==0) { for(int i=0;i<12;i++) { cursor_increments++; if(ShowCursor(TRUE)>=0) break; } }
        { TRACKMOUSEEVENT track={sizeof(track),TME_LEAVE,window,0}; TrackMouseEvent(&track); }
        return TRUE;
    case WM_MOUSELEAVE:
        RestoreCursor(); hover=-1; Refresh(); return 0;
    case WM_MOUSEACTIVATE: return MA_NOACTIVATE;
    case WM_ERASEBKGND: return 1;
    case WM_PAINT: {
        PAINTSTRUCT paint;
        HDC target=BeginPaint(window,&paint);
        HDC canvas=CreateCompatibleDC(target),source=CreateCompatibleDC(target);
        HBITMAP image=CreateCompatibleBitmap(target,width,height);
        HGDIOBJ prior=SelectObject(canvas,image);
        SetMapMode(canvas,MM_ANISOTROPIC);
        SetWindowExtEx(canvas,logical_width,logical_height,NULL);
        SetViewportExtEx(canvas,width,height,NULL);
        SetStretchBltMode(canvas,HALFTONE); SetBrushOrgEx(canvas,0,0,NULL);
        Bitmap(canvas,source,context==1 ? background : modal_background,0,0,logical_width,logical_height);
        int current=IndexOfRole(chosen);
        if(current<0) current=7;
        if(has_banner) {
            if(context==1) Bitmap(canvas,source,banners[current],5,4,303,51);
            else ModalHeader(canvas,source,modal_headers[current]);
        }
        for(int i=0;i<columns*rows;i++) {
            int index=FilteredIndex(first_row*columns+i,category);
            if(index<0) continue;
            int cx=grid_x+(i%columns)*cell_w,cy=grid_y+(i/columns)*cell_h;
            int state=characters[index].role==chosen ? 2 : index==hover ? 1 : 0;
            Bitmap(canvas,source,cells[index][state],cx,cy,cell_w,cell_h);
            if(index==hover || characters[index].role==chosen) {
                RECT box={cx+1,cy+1,cx+cell_w-1,cy+cell_h-1};
                HBRUSH border=CreateSolidBrush(index==hover ? RGB(255,231,64) : RGB(58,239,255));
                FrameRect(canvas,&box,border); DeleteObject(border);
            }
        }
        if(Count(category)==0) {
            RECT box={8,80,288,170};
            SetBkMode(canvas,TRANSPARENT); SetTextColor(canvas,RGB(205,244,255));
            const WCHAR *hint=context==3 ? L"在角色列表中右键头像可收藏" : L"在背包的选角框中收藏角色";
            DrawTextW(canvas,hint,-1,&box,DT_CENTER|DT_VCENTER|DT_SINGLELINE);
        }
        Bitmap(canvas,source,arrow_up,bar_x,grid_y,15,14);
        Bitmap(canvas,source,arrow_down,bar_x,grid_y+GridHeight()-14,15,14);
        Bitmap(canvas,source,thumb,bar_x+1,ThumbTop(),13,ThumbHeight());
        int step=context==1 ? (logical_width-12)/5 : 85,origin=context==1 ? 6 : 96;
        for(int i=0;i<5;i++) {
            Bitmap(canvas,source,context==1 ? tabs[i][i==category ? 1 : 0] : modal_tabs[i][i==category ? 1 : 0],origin+i*step,tab_y,i==4 ? (context==1 ? 25 : 46) : step-2,context==1 ? 24 : 31);
        }
        if(context!=1) {
            SetBkMode(canvas,TRANSPARENT); SetTextColor(canvas,RGB(235,252,255));
            HFONT font=CreateFontW(-15,0,0,0,FW_BOLD,0,0,0,DEFAULT_CHARSET,0,0,ANTIALIASED_QUALITY,0,L"Microsoft YaHei");
            HGDIOBJ oldfont=SelectObject(canvas,font);
            for(int i=0;i<2;i++) {
                RECT button={177+i*116,508,287+i*116,542};
                HBRUSH fill=CreateSolidBrush(RGB(0,123,225));FillRect(canvas,&button,fill);DeleteObject(fill);
                DrawTextW(canvas,i==0 ? L"确 定" : L"取 消",-1,&button,DT_CENTER|DT_VCENTER|DT_SINGLELINE);
            }
            SelectObject(canvas,oldfont); DeleteObject(font);
        }
        SetMapMode(canvas,MM_TEXT);
        BitBlt(target,0,0,width,height,canvas,0,0,SRCCOPY);
        SelectObject(canvas,prior); DeleteObject(image);
        DeleteDC(source); DeleteDC(canvas);
        EndPaint(window,&paint);
        return 0;
    }
    case WM_TIMER: {
        if(!IsWindow(owner)) { DestroyPanel(); return 0; }
        DisableLegacyButtons();
        int next=CurrentCharacter(player_index);
        if((context==1 || !popup_open) && next!=chosen) { chosen=next; Refresh(); }
        return 0;
    }
    case WM_MOUSEWHEEL:
        ScrollTo(first_row-(GET_WHEEL_DELTA_WPARAM(wp)>0 ? 1 : -1));
        return 0;
    case WM_LBUTTONDOWN:
        if(width<=0 || height<=0) return 0;
        x=GET_X_LPARAM(lp)*logical_width/width; y=GET_Y_LPARAM(lp)*logical_height/height;
        if(context!=1 && y>=508 && y<542) {
            if(x>=177 && x<287) CloseChooser(TRUE);
            else if(x>=293 && x<403) CloseChooser(FALSE);
            return 0;
        }
        if(TabAt(x,y)>=0) {
            category=TabAt(x,y); first_row=0; hover=-1; Refresh(); return 0;
        }
        if(x>=bar_x && y>=grid_y && y<grid_y+GridHeight()) {
            if(y<grid_y+14) ScrollTo(first_row-1);
            else if(y>=grid_y+GridHeight()-14) ScrollTo(first_row+1);
            else if(y>=ThumbTop() && y<ThumbTop()+ThumbHeight()) {
                drag_offset=y-ThumbTop(); SetCapture(context==1 ? owner : window);
            } else ScrollTo(first_row+(y<ThumbTop() ? -3 : 3));
            return 0;
        }
        {
            int index=Hit(x,y);
            if(context==1) player_index=0;
            if(index>=0 && (context!=1 || SelectRole(characters[index].role))) {
                chosen=characters[index].role; last_picked=chosen; Refresh();
            }
        }
        return 0;
    case WM_RBUTTONDOWN:
        if(width<=0 || height<=0) return 0;
        x=GET_X_LPARAM(lp)*logical_width/width; y=GET_Y_LPARAM(lp)*logical_height/height;
        {
            int index=Hit(x,y);
            if(index>=0 && context==1) {
                int slot=RoomSlot(1);
                if(slot>=0 && slot<8) {
                    int previous=player_index;
                    player_index=1;
                    if(SelectRole(characters[index].role)) {
                        chosen=characters[index].role;
                        last_picked=chosen;
                        Refresh();
                    } else player_index=previous;
                    return 0;
                }
            }
            if(context!=3 || index<0) return 0;
            int role=characters[index].role;
            if(role>=0 && role<32 && role!=13) {
                favorites^=1u<<role;
#ifndef PANEL_TESTING
                WCHAR value[32]; wsprintfW(value,L"%u",favorites);
                WritePrivateProfileStringW(L"Characters",L"Favorites",value,settings);
#endif
                first_row=Clamp(first_row,0,LastRow()); Refresh();
            }
        }
        return 0;
    case WM_LBUTTONUP:
        drag_offset=-1;
        if(GetCapture()==window || (context==1 && GetCapture()==owner)) ReleaseCapture();
        return 0;
    case WM_CAPTURECHANGED:
    case WM_CANCELMODE:
        drag_offset=-1;
        return 0;
    case WM_MOUSEMOVE:
        if(width<=0 || height<=0) return 0;
        x=GET_X_LPARAM(lp)*logical_width/width; y=GET_Y_LPARAM(lp)*logical_height/height;
        if(drag_offset>=0 && (wp&MK_LBUTTON)) {
            int travel=GridHeight()-28-ThumbHeight();
            if(travel>0) ScrollTo(((y-grid_y-14-drag_offset)*LastRow()+travel/2)/travel);
        } else {
            int index=Hit(x,y);
            if(index!=hover) { hover=index; Refresh(); }
        }
        return 0;
    case WM_CLOSE:
        DestroyPanel(); return 0;
    default: return DefWindowProcW(window,message,wp,lp);
    }
}
static void DestroyPanel(void) {
    if(destroying) return;
    NoteLifecycle("DestroyPanel.begin\r\n");
    destroying=TRUE;
    RestoreCursor();
    if(panel) {
        if(GetCapture()==panel || GetCapture()==owner) ReleaseCapture();
        KillTimer(panel,1); DestroyWindow(panel); panel=NULL;
    }
    if(owner && original_owner_proc && IsWindow(owner))
        SetWindowLongPtrW(owner,GWLP_WNDPROC,(LONG_PTR)original_owner_proc);
    if(owner && original_owner_style && IsWindow(owner)) SetWindowLongPtrW(owner,GWL_STYLE,original_owner_style);
    original_owner_proc=NULL;
    original_owner_style=0;
    owner=NULL;
    NoteLifecycle("FreeArt.begin\r\n");
    FreeArt();
    NoteLifecycle("DestroyPanel.end\r\n");
    destroying=FALSE;
}
static void Attach(void) {
    if(ending || context==0) return;
    DisableLegacyButtons();
    if(panel) return;
    HWND candidate=GetActiveWindow();
    DWORD pid=0;
    if(candidate) GetWindowThreadProcessId(candidate,&pid);
    if(!candidate || pid!=GetCurrentProcessId()) return;
    owner=candidate;
    original_owner_style=GetWindowLongPtrW(owner,GWL_STYLE);
    if(context!=1) SetWindowLongPtrW(owner,GWL_STYLE,original_owner_style|WS_CLIPCHILDREN);
    if(!LoadArt()) { FreeArt(); owner=NULL; return; }
    WNDCLASSW type={0};
    type.lpfnWndProc=PanelProc; type.hInstance=instance; type.hCursor=game_cursor;
    type.lpszClassName=L"PopTag.NationalCharacterPanel.Trial";
    if(!RegisterClassW(&type) && GetLastError()!=ERROR_CLASS_ALREADY_EXISTS) { FreeArt(); owner=NULL; return; }
    panel=CreateWindowExW(WS_EX_NOACTIVATE,type.lpszClassName,L"选择人物",
                         WS_CHILD|WS_CLIPSIBLINGS,0,0,logical_width,logical_height,owner,NULL,instance,NULL);
    if(!panel) { FreeArt(); owner=NULL; return; }
    original_owner_proc=(WNDPROC)SetWindowLongPtrW(owner,GWLP_WNDPROC,(LONG_PTR)OwnerProc);
    category=0; first_row=0; hover=-1; drag_offset=-1; player_index=0;
#ifndef PANEL_TESTING
    if(context==2 && shop_stage) player_index=Clamp(*(int*)((char*)shop_stage+0x7b38),0,1);
    if(context==3 && profile_dialog) player_index=Clamp(*(int*)((char*)profile_dialog+0x19360),0,1);
#endif
    chosen=CurrentCharacter(player_index);
    favorites=GetPrivateProfileIntW(L"Characters",L"Favorites",0,settings);
    SetWindowTextW(owner,L"泡泡堂");
    Reposition(); ShowWindow(panel,popup_open && context!=1 ? SW_SHOWNOACTIVATE : SW_HIDE); SetTimer(panel,1,150,NULL);
}
// Called around the game's blocking modal loop, including map selection.
// Hide before its first paint; resume only on a subsequent complete room paint.
__declspec(dllexport) void NativeModalBegin(void) {
    native_modal_depth++;
    if(context==1 && panel) { ShowWindow(panel,SW_HIDE); RestoreCursor(); }
}
__declspec(dllexport) void NativeModalEnd(void) {
    if(native_modal_depth>0) native_modal_depth--;
}
static void ToggleNativeChooser(void *stage,int kind) {
    if(kind==2) shop_stage=stage; else profile_dialog=stage;
    if(context!=kind || !panel) {
        DestroyPanel(); ConfigureLayout(kind); ending=FALSE; Attach();
    }
    if(!panel) return;
#ifndef PANEL_TESTING
    player_index=Clamp(*(int*)((char*)stage+(kind==2 ? 0x7b38 : 0x19360)),0,1);
#endif
    if(popup_open) { CloseChooser(FALSE); return; }
    chosen=CurrentCharacter(player_index); popup_open=TRUE;
    Reposition(); ShowWindow(panel,SW_SHOWNOACTIVATE); Refresh();
}
__declspec(dllexport) void ToggleShopChooser(void *stage) { ToggleNativeChooser(stage,2); }
__declspec(dllexport) void ToggleProfileChooser(void *stage) { ToggleNativeChooser(stage,3); }
__declspec(dllexport) void BeginRoom(void *stage) {
    EnsureSelectorRecorder();NoteLifecycle("BeginRoom\r\n");
    DestroyPanel();
    room_stage=stage; room_ready=FALSE; ending=FALSE; last_picked=-1;
    ConfigureLayout(1);
#ifndef PANEL_TESTING
    native_room_loaded=0;
#endif
    Attach();
}
__declspec(dllexport) void RefreshRoom(void *stage) {
    if(stage==room_stage && !ending) Attach();
}
__declspec(dllexport) void EndRoom(void) {
    NoteLifecycle("EndRoom.begin\r\n");
    room_ready=FALSE;
    room_stage=NULL;
    if(context==1) { ending=TRUE; DestroyPanel(); context=0; }
    NoteLifecycle("EndRoom.end\r\n");
}
__declspec(dllexport) void RoomFrame(void *stage) {
    if(stage!=room_stage || context!=1 || ending) return;
    room_ready=TRUE; Attach();
    if(native_modal_depth>0) {
        if(panel) ShowWindow(panel,SW_HIDE);
        RestoreCursor(); return;
    }
    // Native room paint and native transition/fade share the same backbuffer.
    // Never ShowWindow here: a child surface would escape that transition.
    if(panel) ShowWindow(panel,SW_HIDE);
    DrawNativeRoom();
}
__declspec(dllexport) void RoomLeaving(void *stage) {
    if(stage!=room_stage || context!=1) return;
    room_ready=FALSE;
    if(panel) ShowWindow(panel,SW_HIDE);
    RestoreCursor();
}
#ifndef PANEL_TESTING
static void *shop_backdrops[32];
static void ApplyShopBackdrop(void *stage) {
    int player=Clamp(*(int*)((char*)stage+0x7b38),0,1),role=CurrentCharacter(player);
    if(role<0 || role>=32 || role==13 || IndexOfRole(role)<0) return;
    if(!shop_backdrops[role]) {
        char name[80];wsprintfA(name,"LocalShop/Backdrop-%02d",role);
        void *manager=*(void**)0xa37944;
        if(manager) shop_backdrops[role]=((LoadNativeSpriteFn)0x75ec60)(manager,name,0,0,0);
    }
    if(shop_backdrops[role]) *(void**)((char*)stage+0x7690)=shop_backdrops[role];
}
#endif
__declspec(dllexport) void TouchShop(void *stage) {
#ifndef PANEL_TESTING
    if(shop_stage!=stage) ZeroMemory(shop_backdrops,sizeof(shop_backdrops));
#endif
    shop_stage=stage;
    if(profile_dialog) return;
    if(context!=2) { DestroyPanel(); ConfigureLayout(2); ending=FALSE; }
    Attach();
#ifndef PANEL_TESTING
    ApplyShopBackdrop(stage);
#endif
}
__declspec(dllexport) void EndShop(void) {
    shop_stage=NULL;
#ifndef PANEL_TESTING
    ZeroMemory(shop_backdrops,sizeof(shop_backdrops));
#endif
    if(context==2) { DestroyPanel(); context=0; ending=TRUE; }
}
__declspec(dllexport) void BeginProfile(void *dialog) {
    DestroyPanel(); profile_dialog=dialog; ConfigureLayout(3); ending=FALSE; Attach();
}
__declspec(dllexport) void EndProfile(void) {
    DestroyPanel(); profile_dialog=NULL; context=0;
    if(room_stage) { ConfigureLayout(1); ending=FALSE; Attach(); }
    else if(shop_stage) TouchShop(shop_stage);
}
__declspec(dllexport) void RememberChoice(int player,int role) {
    if(player<0 || player>=2 || IndexOfRole(role)<0) return;
    // An eight-slot shop/profile filter refresh is not a new player choice.
    // Explicit base choices set remembered before entering that native path.
    int current=remembered[player];
    if((context==2 || context==3) && role<8 && current>7 && current<32 && current!=13 && IndexOfRole(current)>=0) return;
    remembered[player]=role;
}
__declspec(dllexport) int ResolveSelection(int player,int fallback) {
    return player>=0 && player<2 && IndexOfRole(remembered[player])>=0 ? remembered[player] : fallback;
}
__declspec(dllexport) int ResolvePreview(int player,int fallback) {
    int wanted=ResolveSelection(player,fallback);
#ifndef PANEL_TESTING
    if(wanted==13 || IndexOfRole(fallback)<0 || BaseRole(wanted)!=BaseRole(fallback)) return fallback;
#endif
    return wanted;
}
// A model is previewable only when its full resource set was validated.
// This is deliberately separate from the shop's eight base item filters.
__declspec(dllexport) int SupportsPlayableModel(int role) {
    return role!=13 && IndexOfRole(role)>=0;
}
__declspec(dllexport) int ResolveBaseRole(int role) {
    return role>=0 && role<32 ? base_roles[role] : 6;
}
// The former popup entry point now only exposes the already embedded panel.
__declspec(dllexport) int ChooseCharacter(HWND ignored) {
    (void)ignored; Attach(); return -1;
}
__declspec(dllexport) int ModelAt(int index) { return index>=0 && index<CHARACTER_COUNT ? characters[index].role : -1; }
__declspec(dllexport) int RoleAtFiltered(int row,int column,int scroll,int filter) {
    if(row<0 || row>=3 || column<0 || column>=4 || scroll<0 || filter<0 || filter>4) return -1;
    int rows=(Count(filter)+3)/4;
    if(scroll>(rows>3 ? rows-3 : 0)) return -1;
    int index=FilteredIndex(scroll*4+row*4+column,filter);
    return index>=0 ? characters[index].role : -1;
}
__declspec(dllexport) int LastPicked(void) { return last_picked; }
#ifdef PANEL_TESTING
__declspec(dllexport) int VerifyModalVisibility(void) {
    owner=CreateWindowExW(0,L"STATIC",L"selector test",WS_POPUP,-30000,-30000,800,600,NULL,NULL,instance,NULL);
    panel=CreateWindowExW(0,L"STATIC",L"helper",WS_CHILD,0,0,313,239,owner,NULL,instance,NULL);
    context=1;room_stage=(void*)1;room_ready=TRUE;ending=FALSE;native_modal_depth=0;native_room_frames=0;
    RoomFrame((void*)1);if(IsWindowVisible(panel)||native_room_frames!=1)return 0;
    NativeModalBegin();RoomFrame((void*)1);if(IsWindowVisible(panel)||native_room_frames!=1)return 0;
    NativeModalBegin();NativeModalEnd();RoomFrame((void*)1);if(native_modal_depth!=1||native_room_frames!=1)return 0;
    NativeModalEnd();if(native_room_frames!=1)return 0;
    RoomFrame((void*)1);if(IsWindowVisible(panel)||native_room_frames!=2)return 0;
    ending=TRUE;RoomFrame((void*)1);if(native_room_frames!=2)return 0;ending=FALSE;
    HWND previous_owner=owner;DestroyPanel();DestroyWindow(previous_owner);room_stage=NULL;return 1;
}
__declspec(dllexport) int VerifyShopIdentityGuard(void) {
    context=2;remembered[0]=16;remembered[1]=26;
    RememberChoice(0,5);RememberChoice(0,6);RememberChoice(1,6);
    if(remembered[0]!=16 || remembered[1]!=26)return 0;
    // An explicit basic-avatar choice must still be possible.
    remembered[0]=5;RememberChoice(0,5);if(remembered[0]!=5)return 0;
    remembered[0]=24;RememberChoice(0,4);if(remembered[0]!=24)return 0;
    RememberChoice(0,15);if(remembered[0]!=15)return 0;
    context=1;RememberChoice(0,6);if(remembered[0]!=6)return 0;
    return 1;
}
__declspec(dllexport) int VerifyFavoriteContexts(void) {
    uint32_t previous=favorites;
    for(int kind=1;kind<=3;kind++) {
        ConfigureLayout(kind); width=logical_width; height=logical_height;
        favorites=0; category=1; first_row=0; player_index=0;
        test_current[0]=6; test_current[1]=5;
        LPARAM cell=MAKELPARAM(grid_x+4,grid_y+4);
        PanelProc(NULL,WM_RBUTTONDOWN,0,cell);
        if(test_current[0]!=6 || test_current[1]!=5) return 0;
        if(kind!=3) {
            if(favorites || Count(4)) return 0;
            continue;
        }
        if(!(favorites&1u) || Count(4)!=1) return 0;
        category=4; first_row=0;
        if(FilteredIndex(0,4)!=IndexOfRole(0))return 0;
        PanelProc(NULL,WM_RBUTTONDOWN,0,cell);
        if(favorites || Count(4))return 0;
    }
    favorites=previous;return 1;
}
__declspec(dllexport) int VerifyMouseRouting(void) {
    ConfigureLayout(1);
    test_two_players=TRUE;
    test_current[0]=6; test_current[1]=5;
    favorites=0; category=3; first_row=0; width=WIDTH; height=HEIGHT;
    LPARAM cell=MAKELPARAM(GRID_X+CELL_W+4,GRID_Y+4);
    PanelProc(NULL,WM_RBUTTONDOWN,0,cell);
    if(test_current[0]!=6 || test_current[1]!=24 || favorites || player_index!=1) return 0;
    test_two_players=FALSE;
    PanelProc(NULL,WM_RBUTTONDOWN,0,cell);
    if(test_current[1]!=24 || favorites) return 0;
    category=2; first_row=0;
    cell=MAKELPARAM(GRID_X+4,GRID_Y+CELL_H+4);
    PanelProc(NULL,WM_LBUTTONDOWN,0,cell);
    return test_current[0]==10 && test_current[1]==24 && player_index==0;
}
__declspec(dllexport) int VerifyContextIdentity(void) {
    remembered[0]=10; remembered[1]=24;
    if(ResolveSelection(0,4)!=10 || ResolveSelection(1,4)!=24 || ResolveSelection(2,4)!=4) return 0;
    for(int kind=1;kind<=3;kind++) {
        ConfigureLayout(kind);
        category=0;
        if(Hit(grid_x+cell_w/2,grid_y+cell_h/2)!=FilteredIndex(0,category)) return 0;
        category=0;
        for(int scroll=0;scroll<=LastRow();scroll++) {
            first_row=scroll;
            for(int row=0;row<rows;row++) for(int col=0;col<columns;col++) {
                int expected=FilteredIndex(scroll*columns+row*columns+col,category);
                if(Hit(grid_x+col*cell_w+2,grid_y+row*cell_h+2)!=expected) return 0;
            }
        }
        if(ResolveSelection(0,4)!=10 || ResolveSelection(1,4)!=24) return 0;
    }
    ConfigureLayout(1); return 1;
}
__declspec(dllexport) int VerifyDialogTransaction(void) {
    ConfigureLayout(3); category=2; test_current[0]=6; player_index=0; popup_open=TRUE;
    width=logical_width; height=logical_height;
    int x=grid_x+2,y=grid_y+2;
    PanelProc(NULL,WM_LBUTTONDOWN,0,MAKELPARAM(x,y));
    if(chosen!=17 || test_current[0]!=6) return 0;
    CloseChooser(FALSE);
    if(test_current[0]!=6 || popup_open || chosen!=6) return 0;
    popup_open=TRUE;
    PanelProc(NULL,WM_LBUTTONDOWN,0,MAKELPARAM(x,y));
    CloseChooser(TRUE);
    if(test_current[0]!=17 || popup_open) return 0;
    PanelProc(NULL,WM_SETCURSOR,0,0);
    PanelProc(NULL,WM_MOUSELEAVE,0,0);
    if(cursor_increments!=0) return 0;
    ConfigureLayout(1);return 1;
}
#endif
BOOL WINAPI DllMain(HINSTANCE module,DWORD reason,LPVOID reserved) {
    (void)reserved;
    if(reason==DLL_PROCESS_ATTACH) { instance=module; DisableThreadLibraryCalls(module); }
    return TRUE;
}
