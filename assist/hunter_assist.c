/*
 * hunter-assist - ESP overlay and aim assist for theHunter Classic, OFFLINE ONLY.
 *
 * Reads the game's memory from outside (ReadProcessMemory). It never writes
 * to the game, never injects anything, and aims by moving the mouse the way
 * a player would. It refuses to run unless this PC routes theHunter to the
 * offline emulator, so it cannot be used against other players while the
 * official servers exist.
 *
 * How it finds things (theHunter.exe game_version 2026081804, 32-bit):
 *
 *   Objects are found by their C++ vtable, read from the client's RTTI:
 *     CAnimalCharacter 0x00E7D294   CDeerCharacter        0x00E7BCF4
 *     CFelineCharacter 0x00E7BF8C   CWolfCharacter        0x00E7C534
 *     CBirdCharacter   0x00E7BA5C   CWaterfowlCharacter   0x00E7B6E4
 *     CWaterBuffaloCharacter 0x00E7C29C   CDogCharacter 0x00E7B264 (your dog: ignored)
 *     CCharacter       0x00E88D74 (the hunter)   CCameraObject 0x00E7CEB4
 *   Every live object starts with its vtable pointer, so a scan of the game's
 *   writable memory for those values lists every animal in the world.
 *
 *   Where an object keeps its position is calibrated at run time, not
 *   assumed: the launcher writes the position the game itself last reported
 *   (its heartbeat) to a file, the hunter's object is searched for that
 *   triple, and the same layout is cross-checked against every animal.
 *   The camera is the orthonormal 4x4 at the hunter's eye; the projection is
 *   the perspective matrix whose aspect ratio matches the game window.
 *
 * Usage (normally started by the launcher):
 *   hunter-assist --pid N --position-file FILE [--esp] [--aim] [--aim-key VK]
 *                 [--smooth N] [--aim-cone DEG] [--max-dist M] [--probe]
 *
 * Exit codes: 0 normal, 2 refused (not offline / bad args), 3 attach failed,
 *             4 calibration failed (probe mode reports why).
 */
#define WIN32_LEAN_AND_MEAN
#define _CRT_SECURE_NO_WARNINGS
#include <windows.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

/* ------------------------------------------------------------ constants */

typedef struct { uint32_t vtable; uint32_t vtable_legacy; const char *name; int animal; } Klass;

/* Primary vtables: game_version 2026110402; legacy vtables: game_version 2026081804. */
static const Klass CLASSES[] = {
    { 0x00E68A94, 0x00E7D294, "Animal",        1 },
    { 0x00E6758C, 0x00E7BCF4, "Deer",          1 },
    { 0x00E67824, 0x00E7BF8C, "Big cat",       1 },
    { 0x00E67D54, 0x00E7C534, "Wolf",          1 },
    { 0x00E672D4, 0x00E7BA5C, "Bird",          1 },
    { 0x00E66EB4, 0x00E7B6E4, "Waterfowl",     1 },
    { 0x00E67ABC, 0x00E7C29C, "Water buffalo", 1 },
    { 0x00E66A6C, 0x00E7B264, "Dog",           0 },
    { 0x00E70314, 0x00E88D74, "Hunter",        0 },
    { 0x00E686B4, 0x00E7CEB4, "Camera",        0 },
};
#define NCLASS (sizeof(CLASSES) / sizeof(CLASSES[0]))
#define K_HUNTER 8
#define K_CAMERA 9

#define MAX_OBJ 4096
#define OBJ_READ 0x1000        /* bytes of each object examined for a position */

/* ------------------------------------------------------------- options */

static DWORD g_pid;
static char g_posfile[MAX_PATH];
static int g_esp, g_aim, g_probe;
static int g_aimkey = VK_RBUTTON;
static double g_smooth = 4.0;       /* frames to close the gap */
static double g_cone = 12.0;        /* degrees around the crosshair */
static double g_maxdist = 400.0;    /* metres */

/* --------------------------------------------------------------- memory */

static HANDLE g_proc;

static int rd(uint32_t addr, void *buf, size_t n) {
    SIZE_T got = 0;
    return addr >= 0x10000 && ReadProcessMemory(g_proc, (LPCVOID)(uintptr_t)addr, buf, n, &got) && got == n;
}

static int rdf(uint32_t addr, float *f, int n) { return rd(addr, f, sizeof(float) * (size_t)n); }

typedef struct { float x, y, z; } V3;
static V3 v3(float x, float y, float z) { V3 v = { x, y, z }; return v; }
static V3 sub(V3 a, V3 b) { return v3(a.x - b.x, a.y - b.y, a.z - b.z); }
static float dot(V3 a, V3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
static float len(V3 a) { return sqrtf(dot(a, a)); }
static int finite3(V3 v) { return isfinite(v.x) && isfinite(v.y) && isfinite(v.z); }

/* Objects found by vtable scan. */
typedef struct { uint32_t addr; int klass; } Obj;
static Obj g_obj[MAX_OBJ];
static int g_nobj;

static void scan_objects(void) {
    MEMORY_BASIC_INFORMATION mbi;
    uint32_t a = 0x10000;
    static uint8_t buf[1 << 20];
    g_nobj = 0;
    while (a < 0xFFFF0000u && VirtualQueryEx(g_proc, (LPCVOID)(uintptr_t)a, &mbi, sizeof mbi)) {
        uint32_t base = (uint32_t)(uintptr_t)mbi.BaseAddress, size = (uint32_t)mbi.RegionSize;
        int rw = mbi.State == MEM_COMMIT && (mbi.Protect & (PAGE_READWRITE | PAGE_EXECUTE_READWRITE))
                 && !(mbi.Protect & PAGE_GUARD) && mbi.Type == MEM_PRIVATE;
        if (rw) {
            for (uint32_t off = 0; off < size; off += sizeof buf) {
                uint32_t n = size - off < sizeof buf ? size - off : (uint32_t)sizeof buf;
                SIZE_T got = 0;
                if (!ReadProcessMemory(g_proc, (LPCVOID)(uintptr_t)(base + off), buf, n, &got)) continue;
                for (uint32_t i = 0; i + 4 <= got; i += 4) {
                    uint32_t v = *(uint32_t *)(buf + i);
                    if (v < 0x00E66000 || v > 0x00E89000) continue;
                    for (int k = 0; k < (int)NCLASS; k++) {
                        if ((v == CLASSES[k].vtable || v == CLASSES[k].vtable_legacy) && g_nobj < MAX_OBJ) {
                            g_obj[g_nobj].addr = base + off + i;
                            g_obj[g_nobj].klass = k;
                            g_nobj++;
                        }
                    }
                }
            }
        }
        uint32_t next = base + size;
        if (next <= a) break;
        a = next;
    }
}

/* ---------------------------------------------------------- calibration */

/* A position path: object + off, or *(object + ptr) + off when ptr >= 0. */
typedef struct { int ptr; int off; int ok; } Path;
static Path g_pos;

static int read_pos(uint32_t obj, Path p, V3 *out) {
    uint32_t at = obj;
    if (p.ptr >= 0) {
        uint32_t q;
        if (!rd(obj + (uint32_t)p.ptr, &q, 4)) return 0;
        at = q;
    }
    float f[3];
    if (!rdf(at + (uint32_t)p.off, f, 3)) return 0;
    *out = v3(f[0], f[1], f[2]);
    return finite3(*out) && fabsf(out->x) < 20000 && fabsf(out->z) < 20000 && fabsf(out->y) < 5000;
}

static int read_heartbeat(V3 *p, long long *age_ms) {
    FILE *f = fopen(g_posfile, "r");
    if (!f) return 0;
    double x, y, z; long long t;
    int ok = fscanf(f, "%lf %lf %lf %lld", &x, &y, &z, &t) == 4;
    fclose(f);
    if (!ok) return 0;
    *p = v3((float)x, (float)y, (float)z);
    FILETIME ft; GetSystemTimeAsFileTime(&ft);
    long long now = (((long long)ft.dwHighDateTime << 32 | ft.dwLowDateTime) - 116444736000000000LL) / 10000;
    *age_ms = now - t;
    return 1;
}

/* Score a candidate path by how many animals it puts somewhere plausible. */
static int animal_votes(Path p, V3 hunter) {
    int votes = 0;
    for (int i = 0; i < g_nobj; i++) {
        if (!CLASSES[g_obj[i].klass].animal) continue;
        V3 a;
        if (read_pos(g_obj[i].addr, p, &a) && len(sub(a, hunter)) < 3000 && (a.x != 0 || a.z != 0)) votes++;
    }
    return votes;
}

static int calibrate_position(V3 hb, double tolerance) {
    Path best = { -1, 0, 0 };
    int best_votes = -1, best_direct = 0;
    for (int i = 0; i < g_nobj; i++) {
        if (g_obj[i].klass != K_HUNTER) continue;
        static uint8_t obj[OBJ_READ];
        if (!rd(g_obj[i].addr, obj, OBJ_READ)) continue;
        /* direct fields */
        for (int off = 4; off + 12 <= OBJ_READ; off += 4) {
            float *f = (float *)(obj + off);
            if (fabsf(f[0] - hb.x) < tolerance && fabsf(f[1] - hb.y) < tolerance && fabsf(f[2] - hb.z) < tolerance) {
                Path p = { -1, off, 1 };
                int v = animal_votes(p, hb) + 1000;   /* a direct field beats a pointer hop */
                if (v > best_votes) { best_votes = v; best = p; best_direct = 1; }
            }
        }
        /* one pointer hop */
        for (int po = 4; po + 4 <= 0x400; po += 4) {
            uint32_t q = *(uint32_t *)(obj + po);
            if (q < 0x10000 || (q & 3)) continue;
            static uint8_t sub_[0x400];
            if (!rd(q, sub_, sizeof sub_)) continue;
            for (int off = 0; off + 12 <= (int)sizeof sub_; off += 4) {
                float *f = (float *)(sub_ + off);
                if (fabsf(f[0] - hb.x) < tolerance && fabsf(f[1] - hb.y) < tolerance && fabsf(f[2] - hb.z) < tolerance) {
                    Path p = { po, off, 1 };
                    int v = animal_votes(p, hb);
                    if (!best_direct && v > best_votes) { best_votes = v; best = p; }
                }
            }
        }
    }
    g_pos = best;
    if (g_pos.ok) {
        printf("CALIBRATED position: %s0x%X%s (animals agreeing: %d)\n",
               g_pos.ptr >= 0 ? "*(obj+0x" : "obj+", g_pos.ptr >= 0 ? (unsigned)g_pos.ptr : (unsigned)g_pos.off,
               g_pos.ptr >= 0 ? ")" : "", best_votes >= 1000 ? best_votes - 1000 : best_votes);
        if (g_pos.ptr >= 0) printf("      inner offset 0x%X\n", (unsigned)g_pos.off);
    }
    return g_pos.ok;
}

/* Camera: an orthonormal 3x3 whose translation is the hunter's eye. */
static uint32_t g_cam_addr;          /* address of the 4x4 (16 floats) */
static int g_cam_transposed;         /* 1 when stored column-major */

static int ortho_at(const float *m, int transposed, V3 *r, V3 *u, V3 *f, V3 *t) {
#define M(i, j) (transposed ? m[(j) * 4 + (i)] : m[(i) * 4 + (j)])
    *r = v3(M(0, 0), M(0, 1), M(0, 2));
    *u = v3(M(1, 0), M(1, 1), M(1, 2));
    *f = v3(M(2, 0), M(2, 1), M(2, 2));
    *t = v3(M(3, 0), M(3, 1), M(3, 2));
    float w0 = M(0, 3), w1 = M(1, 3), w2 = M(2, 3), w3 = M(3, 3);
#undef M
    if (!finite3(*r) || !finite3(*u) || !finite3(*f) || !finite3(*t)) return 0;
    if (fabsf(len(*r) - 1) > 0.02f || fabsf(len(*u) - 1) > 0.02f || fabsf(len(*f) - 1) > 0.02f) return 0;
    if (fabsf(dot(*r, *u)) > 0.02f || fabsf(dot(*r, *f)) > 0.02f || fabsf(dot(*u, *f)) > 0.02f) return 0;
    if (fabsf(w0) > 1e-3f || fabsf(w1) > 1e-3f || fabsf(w2) > 1e-3f || fabsf(w3 - 1) > 1e-3f) return 0;
    return 1;
}

static int calibrate_camera(V3 hunter) {
    g_cam_addr = 0;
    double best = 1e9;
    for (int i = 0; i < g_nobj; i++) {
        if (g_obj[i].klass != K_CAMERA) continue;
        static uint8_t obj[0x800];
        if (!rd(g_obj[i].addr, obj, sizeof obj)) continue;
        for (int pass = 0; pass < 2; pass++) {
            for (int off = 0; off + 64 <= (int)sizeof obj; off += 4) {
                V3 r, u, f, t;
                if (!ortho_at((float *)(obj + off), pass, &r, &u, &f, &t)) continue;
                double d = len(sub(t, hunter));
                if (d < 6 && d < best) { best = d; g_cam_addr = g_obj[i].addr + off; g_cam_transposed = pass; }
            }
        }
    }
    if (g_cam_addr) printf("CALIBRATED camera: 0x%08X%s, %.1f m from the hunter's feet\n",
                           g_cam_addr, g_cam_transposed ? " (column-major)" : "", best);
    return g_cam_addr != 0;
}

/* Projection: perspective matrix whose aspect matches the window. */
static uint32_t g_proj_addr;
static int g_proj_transposed;

static int proj_ok(const float *m, int tr, float aspect) {
#define P(i, j) (tr ? m[(j) * 4 + (i)] : m[(i) * 4 + (j)])
    float a = P(0, 0), b = P(1, 1);
    if (!(a > 0.2f && a < 30 && b > 0.2f && b < 30)) return 0;
    if (fabsf(b / a - aspect) > 0.03f * aspect) return 0;
    if (P(0, 1) != 0 || P(0, 2) != 0 || P(0, 3) != 0 || P(1, 0) != 0 || P(1, 2) != 0 || P(1, 3) != 0) return 0;
    if (P(3, 0) != 0 || P(3, 1) != 0 || P(3, 3) != 0) return 0;
    if (fabsf(fabsf(P(2, 3)) - 1) > 1e-4f) return 0;
#undef P
    return 1;
}

static int calibrate_projection(float aspect) {
    MEMORY_BASIC_INFORMATION mbi;
    uint32_t a = 0x10000;
    static uint8_t buf[1 << 20];
    g_proj_addr = 0;
    while (a < 0xFFFF0000u && VirtualQueryEx(g_proc, (LPCVOID)(uintptr_t)a, &mbi, sizeof mbi)) {
        uint32_t base = (uint32_t)(uintptr_t)mbi.BaseAddress, size = (uint32_t)mbi.RegionSize;
        if (mbi.State == MEM_COMMIT && (mbi.Protect & (PAGE_READWRITE | PAGE_EXECUTE_READWRITE)) && !(mbi.Protect & PAGE_GUARD)) {
            for (uint32_t off = 0; off < size && !g_proj_addr; off += sizeof buf - 64) {
                uint32_t n = size - off < sizeof buf ? size - off : (uint32_t)sizeof buf;
                SIZE_T got = 0;
                if (!ReadProcessMemory(g_proc, (LPCVOID)(uintptr_t)(base + off), buf, n, &got) || got < 64) continue;
                for (uint32_t i = 0; i + 64 <= got; i += 4) {
                    for (int tr = 0; tr < 2; tr++) {
                        if (proj_ok((float *)(buf + i), tr, aspect)) {
                            g_proj_addr = base + off + i;
                            g_proj_transposed = tr;
                            break;
                        }
                    }
                    if (g_proj_addr) break;
                }
            }
        }
        if (g_proj_addr) break;
        uint32_t next = base + size;
        if (next <= a) break;
        a = next;
    }
    if (g_proj_addr) printf("CALIBRATED projection: 0x%08X%s\n", g_proj_addr, g_proj_transposed ? " (column-major)" : "");
    return g_proj_addr != 0;
}

/* Current camera basis and projection scale. */
typedef struct { V3 r, u, f, eye; float sx, sy; int ok; } Cam;

static Cam read_camera(float aspect) {
    Cam c; memset(&c, 0, sizeof c);
    float m[16];
    if (!g_cam_addr || !rdf(g_cam_addr, m, 16)) return c;
    if (!ortho_at(m, g_cam_transposed, &c.r, &c.u, &c.f, &c.eye)) return c;
    float p[16];
    if (g_proj_addr && rdf(g_proj_addr, p, 16) && proj_ok(p, g_proj_transposed, aspect)) {
        c.sx = g_proj_transposed ? p[0] : p[0];
        c.sy = p[5];
    } else {
        c.sy = 1.0f / tanf(0.5f * 60.0f * 3.14159265f / 180.0f);   /* 60 degrees vertical */
        c.sx = c.sy / aspect;
    }
    c.ok = 1;
    return c;
}

static int project(Cam *c, V3 w, int width, int height, int *x, int *y) {
    V3 d = sub(w, c->eye);
    float z = dot(d, c->f);
    if (z < 0.5f) return 0;
    *x = (int)(width * 0.5f * (1 + dot(d, c->r) * c->sx / z));
    *y = (int)(height * 0.5f * (1 - dot(d, c->u) * c->sy / z));
    return 1;
}

/* --------------------------------------------------------------- window */

static HWND g_overlay;

static BOOL CALLBACK find_game(HWND h, LPARAM lp) {
    DWORD pid; GetWindowThreadProcessId(h, &pid);
    if (pid == g_pid && IsWindowVisible(h) && GetWindow(h, GW_OWNER) == NULL) { *(HWND *)lp = h; return FALSE; }
    return TRUE;
}

typedef struct { int x, y, h; char text[64]; int target; } Mark;
static Mark g_marks[512];
static int g_nmarks;
static char g_status[160] = "";

static LRESULT CALLBACK overlay_proc(HWND h, UINT msg, WPARAM wp, LPARAM lp) {
    if (msg == WM_PAINT) {
        PAINTSTRUCT ps;
        HDC dc = BeginPaint(h, &ps);
        RECT rc; GetClientRect(h, &rc);
        FillRect(dc, &rc, (HBRUSH)GetStockObject(BLACK_BRUSH));
        SetBkMode(dc, TRANSPARENT);
        HFONT font = CreateFontA(-13, 0, 0, 0, FW_BOLD, 0, 0, 0, DEFAULT_CHARSET, 0, 0, NONANTIALIASED_QUALITY, 0, "Segoe UI");
        HGDIOBJ old = SelectObject(dc, font);
        for (int i = 0; i < g_nmarks; i++) {
            Mark *m = &g_marks[i];
            COLORREF col = m->target ? RGB(255, 80, 40) : RGB(255, 215, 0);
            HPEN pen = CreatePen(PS_SOLID, 2, col);
            HGDIOBJ op = SelectObject(dc, pen);
            SelectObject(dc, GetStockObject(NULL_BRUSH));
            int w = m->h * 2 / 3; if (w < 6) w = 6;
            Rectangle(dc, m->x - w / 2, m->y - m->h, m->x + w / 2, m->y);
            SetTextColor(dc, col);
            TextOutA(dc, m->x - w / 2, m->y + 2, m->text, (int)strlen(m->text));
            SelectObject(dc, op);
            DeleteObject(pen);
        }
        SetTextColor(dc, RGB(120, 255, 120));
        TextOutA(dc, 8, 8, g_status, (int)strlen(g_status));
        SelectObject(dc, old);
        DeleteObject(font);
        EndPaint(h, &ps);
        return 0;
    }
    return DefWindowProcA(h, msg, wp, lp);
}

static void make_overlay(void) {
    WNDCLASSA wc; memset(&wc, 0, sizeof wc);
    wc.lpfnWndProc = overlay_proc;
    wc.hInstance = GetModuleHandleA(NULL);
    wc.lpszClassName = "HunterAssistOverlay";
    wc.hbrBackground = (HBRUSH)GetStockObject(BLACK_BRUSH);
    RegisterClassA(&wc);
    g_overlay = CreateWindowExA(WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE,
                                wc.lpszClassName, "hunter-assist", WS_POPUP, 0, 0, 10, 10, NULL, NULL, wc.hInstance, NULL);
    SetLayeredWindowAttributes(g_overlay, RGB(0, 0, 0), 0, LWA_COLORKEY);
}

/* ------------------------------------------------------------------ aim */

static double g_gain = 900.0;   /* mouse counts per radian; learned */

static void mouse_move(int dx, int dy) {
    INPUT in; memset(&in, 0, sizeof in);
    in.type = INPUT_MOUSE;
    in.mi.dx = dx;
    in.mi.dy = dy;
    in.mi.dwFlags = MOUSEEVENTF_MOVE;
    SendInput(1, &in, sizeof in);
}

/* --------------------------------------------------------------- safety */

/* Only with offline routing: gameserver.thehunter.com must point at this PC. */
static int offline_routing(void) {
    char path[MAX_PATH];
    GetEnvironmentVariableA("SystemRoot", path, sizeof path);
    strcat(path, "\\System32\\drivers\\etc\\hosts");
    FILE *f = fopen(path, "r");
    if (!f) return 0;
    char line[512];
    int ok = 0;
    while (fgets(line, sizeof line, f)) {
        char *hash = strchr(line, '#');
        if (hash) *hash = 0;
        char ip[64], host[256];
        if (sscanf(line, "%63s %255s", ip, host) == 2 && !_stricmp(host, "gameserver.thehunter.com")
            && !strcmp(ip, "127.0.0.1")) ok = 1;
    }
    fclose(f);
    return ok;
}

/* ----------------------------------------------------------------- main */

static void usage(void) {
    puts("hunter-assist --pid N --position-file FILE [--esp] [--aim] [--aim-key VK] [--smooth N]"
         " [--aim-cone DEG] [--max-dist M] [--probe]");
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--pid") && i + 1 < argc) g_pid = (DWORD)strtoul(argv[++i], NULL, 10);
        else if (!strcmp(argv[i], "--position-file") && i + 1 < argc) strncpy(g_posfile, argv[++i], MAX_PATH - 1);
        else if (!strcmp(argv[i], "--esp")) g_esp = 1;
        else if (!strcmp(argv[i], "--aim")) g_aim = 1;
        else if (!strcmp(argv[i], "--probe")) g_probe = 1;
        else if (!strcmp(argv[i], "--aim-key") && i + 1 < argc) g_aimkey = (int)strtol(argv[++i], NULL, 0);
        else if (!strcmp(argv[i], "--smooth") && i + 1 < argc) g_smooth = atof(argv[++i]);
        else if (!strcmp(argv[i], "--aim-cone") && i + 1 < argc) g_cone = atof(argv[++i]);
        else if (!strcmp(argv[i], "--max-dist") && i + 1 < argc) g_maxdist = atof(argv[++i]);
        else { usage(); return 2; }
    }
    if (!g_pid || !g_posfile[0]) { usage(); return 2; }
    if (g_smooth < 1) g_smooth = 1;
    if (!offline_routing()) {
        puts("REFUSED: this PC is not set to offline play. Hunting assist only runs offline, never against other players.");
        return 2;
    }
    g_proc = OpenProcess(PROCESS_VM_READ | PROCESS_QUERY_INFORMATION | SYNCHRONIZE, FALSE, g_pid);
    if (!g_proc) { printf("ERROR: cannot open the game process (%lu).\n", GetLastError()); return 3; }
    BOOL wow = FALSE;
    IsWow64Process(g_proc, &wow);
    if (!wow) { puts("ERROR: that process is not the 32-bit theHunter client."); return 3; }

    puts("STATUS: scanning the game's memory...");
    scan_objects();
    int counts[NCLASS]; memset(counts, 0, sizeof counts);
    for (int i = 0; i < g_nobj; i++) counts[g_obj[i].klass]++;
    printf("FOUND:");
    for (int k = 0; k < (int)NCLASS; k++) if (counts[k]) printf(" %s=%d", CLASSES[k].name, counts[k]);
    printf(" (objects %d)\n", g_nobj);

    V3 hb; long long age = 0;
    if (!read_heartbeat(&hb, &age)) {
        puts("WAITING: the game has not reported its position yet - walk around for a few seconds.");
        for (int i = 0; i < 60 && !read_heartbeat(&hb, &age); i++) Sleep(1000);
        if (!read_heartbeat(&hb, &age)) { puts("FAILED: no position report from the game."); return 4; }
    }
    printf("HEARTBEAT: %.1f %.1f %.1f (%lld s old)\n", hb.x, hb.y, hb.z, age / 1000);
    double tol = 4.0 + (age > 0 ? age / 1000.0 * 6.0 : 0);   /* allow for walking since the report */
    if (tol > 80) tol = 80;
    if (!calibrate_position(hb, tol)) {
        puts("FAILED: could not find the hunter's position in memory. Stand still for 30 seconds and try again.");
        return 4;
    }
    V3 hunter = hb;
    for (int i = 0; i < g_nobj; i++) if (g_obj[i].klass == K_HUNTER && read_pos(g_obj[i].addr, g_pos, &hunter)) break;
    printf("HUNTER: %.1f %.1f %.1f\n", hunter.x, hunter.y, hunter.z);

    HWND game = NULL;
    EnumWindows(find_game, (LPARAM)&game);
    RECT cr = { 0, 0, 1920, 1080 };
    if (game) GetClientRect(game, &cr);
    float aspect = (float)(cr.right - cr.left) / (float)(cr.bottom - cr.top > 0 ? cr.bottom - cr.top : 1);
    int cam_ok = calibrate_camera(hunter);
    int proj_ok_ = calibrate_projection(aspect);
    if (!cam_ok) puts("WARNING: camera not found - the overlay cannot line up with the game.");
    if (!proj_ok_) puts("NOTE: projection not found - assuming a 60 degree field of view.");

    if (g_probe) {
        int shown = 0;
        for (int i = 0; i < g_nobj && shown < 25; i++) {
            if (!CLASSES[g_obj[i].klass].animal) continue;
            V3 a;
            if (read_pos(g_obj[i].addr, g_pos, &a))
                printf("ANIMAL %-13s at %8.1f %7.1f %8.1f  %6.1f m\n", CLASSES[g_obj[i].klass].name, a.x, a.y, a.z,
                       len(sub(a, hunter))), shown++;
        }
        if (cam_ok) {
            Cam c = read_camera(aspect);
            printf("CAMERA eye %.1f %.1f %.1f forward %.3f %.3f %.3f  sx %.3f sy %.3f\n",
                   c.eye.x, c.eye.y, c.eye.z, c.f.x, c.f.y, c.f.z, c.sx, c.sy);
        }
        return cam_ok ? 0 : 4;
    }

    if (g_esp) make_overlay();
    puts("RUNNING: ESP and aim assist are active. Close this or press Stop in the launcher to end.");
    DWORD last_scan = GetTickCount(), last_hb_check = GetTickCount();
    V3 prev_f = v3(0, 0, 0);
    int pending_dx = 0;
    double pending_yaw = 0;

    for (;;) {
        if (WaitForSingleObject(g_proc, 0) == WAIT_OBJECT_0) { puts("STATUS: the game has closed."); break; }
        MSG msg;
        while (PeekMessageA(&msg, NULL, 0, 0, PM_REMOVE)) { TranslateMessage(&msg); DispatchMessageA(&msg); }

        game = NULL;
        EnumWindows(find_game, (LPARAM)&game);
        int fg = game && GetForegroundWindow() == game;
        RECT rc = { 0, 0, 0, 0 };
        POINT tl = { 0, 0 };
        if (game) { GetClientRect(game, &rc); ClientToScreen(game, &tl); }
        int W = rc.right, H = rc.bottom;
        if (H > 0) aspect = (float)W / (float)H;

        if (GetTickCount() - last_scan > 2000) { scan_objects(); last_scan = GetTickCount(); }
        if (GetTickCount() - last_hb_check > 30000) {
            /* if the camera drifted away from the hunter, find it again */
            last_hb_check = GetTickCount();
            for (int i = 0; i < g_nobj; i++) if (g_obj[i].klass == K_HUNTER && read_pos(g_obj[i].addr, g_pos, &hunter)) break;
            Cam t = read_camera(aspect);
            if (!t.ok || len(sub(t.eye, hunter)) > 6) calibrate_camera(hunter);
        }

        for (int i = 0; i < g_nobj; i++) if (g_obj[i].klass == K_HUNTER && read_pos(g_obj[i].addr, g_pos, &hunter)) break;
        Cam c = read_camera(aspect);
        g_nmarks = 0;
        double best_ang = g_cone * 3.14159265 / 180.0;
        V3 best_pt = v3(0, 0, 0);
        int have_target = 0, target_mark = -1;
        if (c.ok) {
            for (int i = 0; i < g_nobj && g_nmarks < 512; i++) {
                if (!CLASSES[g_obj[i].klass].animal) continue;
                V3 a;
                if (!read_pos(g_obj[i].addr, g_pos, &a)) continue;
                float dist = len(sub(a, hunter));
                if (dist > g_maxdist || dist < 1) continue;
                V3 top = v3(a.x, a.y + 1.6f, a.z), chest = v3(a.x, a.y + 0.9f, a.z);
                int x0, y0, x1, y1;
                if (project(&c, a, W, H, &x0, &y0) && project(&c, top, W, H, &x1, &y1)) {
                    Mark *m = &g_marks[g_nmarks++];
                    m->x = x0; m->y = y0; m->h = y0 - y1 > 4 ? y0 - y1 : 4; m->target = 0;
                    snprintf(m->text, sizeof m->text, "%s %.0f m", CLASSES[g_obj[i].klass].name, dist);
                }
                V3 d = sub(chest, c.eye);
                float z = dot(d, c.f);
                if (z > 1) {
                    double ang = atan2(sqrt(pow(dot(d, c.r), 2) + pow(dot(d, c.u), 2)), z);
                    if (ang < best_ang) { best_ang = ang; best_pt = chest; have_target = 1; target_mark = g_nmarks - 1; }
                }
            }
        }
        if (have_target && target_mark >= 0) g_marks[target_mark].target = 1;
        snprintf(g_status, sizeof g_status, "hunter-assist  %s%s  animals in range: %d", g_esp ? "ESP " : "",
                 g_aim ? "AIM(hold)" : "", g_nmarks);

        /* learn the mouse gain from how far the camera actually turned */
        if (c.ok && pending_dx != 0 && (prev_f.x != 0 || prev_f.z != 0)) {
            double turned = atan2(prev_f.x * c.f.z - prev_f.z * c.f.x, prev_f.x * c.f.x + prev_f.z * c.f.z);
            if (fabs(turned) > 1e-4 && fabs(pending_yaw) > 1e-4) {
                double measured = fabs(pending_dx / turned);
                if (measured > 50 && measured < 50000) g_gain = 0.8 * g_gain + 0.2 * measured;
            }
            pending_dx = 0;
        }
        if (c.ok) prev_f = c.f;

        if (g_aim && fg && have_target && (GetAsyncKeyState(g_aimkey) & 0x8000)) {
            V3 d = sub(best_pt, c.eye);
            double z = dot(d, c.f);
            double yaw = atan2(dot(d, c.r), z), pitch = atan2(dot(d, c.u), z);
            int dx = (int)lround(yaw * g_gain / g_smooth), dy = (int)lround(-pitch * g_gain / g_smooth);
            if (dx || dy) {
                mouse_move(dx, dy);
                pending_dx = dx;
                pending_yaw = yaw;
            }
        }

        if (g_overlay) {
            if (game && fg && W > 0) {
                SetWindowPos(g_overlay, HWND_TOPMOST, tl.x, tl.y, W, H, SWP_NOACTIVATE | SWP_SHOWWINDOW);
                InvalidateRect(g_overlay, NULL, FALSE);
            } else {
                ShowWindow(g_overlay, SW_HIDE);
            }
        }
        Sleep(16);
    }
    return 0;
}
