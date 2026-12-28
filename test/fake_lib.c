/* Stand-in for a game engine library. */
#include <string.h>

int il2cpp_init(const char *s) { return (int)strlen(s); }
void *g_ptr = (void *)il2cpp_init;
void *const g_table[] = {(void *)il2cpp_init, &g_ptr};
