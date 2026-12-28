/* The IL2CPP tables the offset export reads, for two images, laid out like a real libil2cpp.so. */
#include <stdint.h>

void TakeDamage(void) {}
void Update(void) {}
void Help(void) {}
/* Exports that Key offsets keeps (g_game, PlayerFire) or leaves out. */
void *g_game;
int g_coins;
void PlayerFire(void) {}
void SetSoundPitch(void) {}
void ma_clip_samples(void) {}
void GetCameraRight(void) {} int _ZTISt11range_error; void il2cpp_stats_get_value(void) {}
void GetFPS(void) {}
/* A C++ name of the game's own, and operator new from the C++ library. */
void _Z10GameUpdatev(void) {}
void _Znwm(void) {}

typedef void (*Method)(void);
typedef struct { const char *name; uint32_t count; const Method *methods; } CodeGenModule;

const Method g_csharp_methods[] = {TakeDamage, 0 /* abstract */, Update, PlayerFire /* a lambda */};
const Method g_plugin_methods[] = {Help};
const CodeGenModule g_csharp_module = {"Assembly-CSharp.dll", 4, g_csharp_methods};
const CodeGenModule g_plugin_module = {"UnityEngine.CoreModule.dll", 1, g_plugin_methods};

/* health, speed, static instance, const, recoil, coinReward, reloadSnd, currentWeapon, Ammo */
static const int32_t player[] = {0x18, 0x1c, 0, 0, 0x20, 0x24, 0x28, 0x2c, 0x30};
static const int32_t vec[] = {0x10, 0x14, 0x18, 0x1c, 0x20}; /* value type: counts the 16-byte object header */
static const int32_t shop[] = {0x10}; /* damage */
static const int32_t *const field_offsets[] = {player, vec, 0, shop, 0};

typedef struct { void *data; uint32_t bits; } Type; /* the low 16 bits are the field attributes */
/* bits 16-23 say what kind of value it is; data says which class or element */
static const Type plain = {0, 0x0006}, is_static = {0, 0x120016}, is_const = {0, 0x0056};
static const Type f32 = {0, 0x0c0006}, i32 = {0, 0x080006};
static const int32_t player_def[] = {1, 18}; /* name and namespace of PlayerController, as the game holds them */
static const Type handle = {(void *)player_def, 0x120006}, array = {(void *)&f32, 0x1d0006};
static const Type *const args[] = {&f32};
static const struct { uint32_t argc; const Type *const *argv; } inst = {1, args};
static const struct { const Type *type; const void *inst; } generic_class = {&is_static, &inst};
static const Type generic = {(void *)&generic_class, 0x150006};
static const Type *const types[] = {&plain, &is_static, &is_const, &f32, &i32, &handle, &array, &generic};

static const int32_t sizes[4];
static const int32_t *const type_sizes[] = {sizes, sizes, sizes, sizes, sizes};

const struct {
    uint64_t generics[6];
    uint64_t types_count; const Type *const *types;
    uint64_t specs_count; const void *specs;
    uint64_t offsets_count; const int32_t *const *offsets;
    uint64_t sizes_count; const int32_t *const *sizes;
} g_metadata_registration = {{0}, 8, types, 0, 0, 5, field_offsets, 5, type_sizes};
