#pragma once

#include <stddef.h>
#include <stdint.h>
#include <string_view>

namespace lspn {

// Slim ELF symbol & prefix resolver for `libart.so` (.dynsym + .symtab).
// Compiles cleanly with -fno-exceptions -fno-rtti and zero libc++_shared.
class ElfResolver {
public:
    ElfResolver() = default;
    ~ElfResolver();

    ElfResolver(const ElfResolver &) = delete;
    ElfResolver &operator=(const ElfResolver &) = delete;

    bool init(const char *soname_suffix);
    void *find_symbol(std::string_view name) const;
    void *find_symbol_prefix(std::string_view prefix) const;

private:
    uintptr_t load_bias_ = 0;
    uint8_t *file_base_ = nullptr;
    size_t file_size_ = 0;

    // Parsed symbol table pointers (point into file_base_)
    const void *dynsym_ = nullptr;
    size_t dynsym_count_ = 0;
    const char *dynstr_ = nullptr;
    size_t dynstr_size_ = 0;

    const void *symtab_ = nullptr;
    size_t symtab_count_ = 0;
    const char *strtab_ = nullptr;
    size_t strtab_size_ = 0;
};

}  // namespace lspn
