// Minimal libpreload.so for artd / installd / dex2oat companion interception.
// Zero STL, -fno-exceptions -fno-rtti, hidden default visibility.

#include <dlfcn.h>
#include <string.h>
#include <unistd.h>

extern "C" {

__attribute__((visibility("default")))
int lspn_preload_version(void) {
    return 102;
}

}  // extern "C"
