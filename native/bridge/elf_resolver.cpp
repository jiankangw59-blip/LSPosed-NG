#include "elf_resolver.h"
#include "../common/mini_log.h"

#include <elf.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

namespace lspn {

#if defined(__LP64__)
using Elf_Ehdr = Elf64_Ehdr;
using Elf_Phdr = Elf64_Phdr;
using Elf_Shdr = Elf64_Shdr;
using Elf_Sym  = Elf64_Sym;
#else
using Elf_Ehdr = Elf32_Ehdr;
using Elf_Phdr = Elf32_Phdr;
using Elf_Shdr = Elf32_Shdr;
using Elf_Sym  = Elf32_Sym;
#endif

ElfResolver::~ElfResolver() {
    if (file_base_ && file_size_ > 0) {
        munmap(file_base_, file_size_);
    }
}

static bool ends_with(const char *str, const char *suffix) {
    size_t slen = strlen(str);
    size_t suflen = strlen(suffix);
    if (suflen > slen) return false;
    return strcmp(str + slen - suflen, suffix) == 0;
}

bool ElfResolver::init(const char *soname_suffix) {
    FILE *fp = fopen("/proc/self/maps", "r");
    if (!fp) return false;

    uintptr_t base_addr = 0;
    uintptr_t base_offset = 0;
    char elf_path[512] = {};
    char line[1024];

    while (fgets(line, sizeof(line), fp)) {
        uintptr_t start = 0, end = 0, offset = 0;
        char perms[8] = {};
        char path[512] = {};
        int matched = sscanf(line, "%lx-%lx %7s %lx %*s %*s %511[^\n]",
                             reinterpret_cast<unsigned long *>(&start),
                             reinterpret_cast<unsigned long *>(&end),
                             perms,
                             reinterpret_cast<unsigned long *>(&offset),
                             path);
        if (matched < 5) continue;
        // Trim leading whitespace from path
        char *p = path;
        while (*p == ' ' || *p == '\t') ++p;
        if (!ends_with(p, soname_suffix)) continue;
        // Take the lowest-offset mapping of the ELF (usually offset 0)
        if (base_addr == 0 || offset < base_offset) {
            base_addr = start;
            base_offset = offset;
            strncpy(elf_path, p, sizeof(elf_path) - 1);
            elf_path[sizeof(elf_path) - 1] = '\0';
            if (offset == 0) break;
        }
    }
    fclose(fp);

    if (base_addr == 0 || elf_path[0] == '\0') {
        LOGE("ElfResolver: failed to locate %s in /proc/self/maps", soname_suffix);
        return false;
    }

    int fd = open(elf_path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        LOGE("ElfResolver: open(%s) failed", elf_path);
        return false;
    }

    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size < static_cast<off_t>(sizeof(Elf_Ehdr))) {
        close(fd);
        return false;
    }

    file_size_ = static_cast<size_t>(st.st_size);
    void *mapped = mmap(nullptr, file_size_, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (mapped == MAP_FAILED) {
        file_size_ = 0;
        return false;
    }
    file_base_ = static_cast<uint8_t *>(mapped);

    const auto *ehdr = reinterpret_cast<const Elf_Ehdr *>(file_base_);
    if (memcmp(ehdr->e_ident, ELFMAG, SELFMAG) != 0) {
        return false;
    }

    // Compute load bias = base_addr - (min PT_LOAD p_vaddr - p_offset)
    uintptr_t min_vaddr = UINTPTR_MAX;
    if (ehdr->e_phoff + static_cast<size_t>(ehdr->e_phnum) * ehdr->e_phentsize <= file_size_) {
        const auto *phdrs = reinterpret_cast<const Elf_Phdr *>(file_base_ + ehdr->e_phoff);
        for (uint16_t i = 0; i < ehdr->e_phnum; ++i) {
            if (phdrs[i].p_type == PT_LOAD) {
                uintptr_t aligned = phdrs[i].p_vaddr - phdrs[i].p_offset;
                if (aligned < min_vaddr) min_vaddr = aligned;
            }
        }
    }
    if (min_vaddr == UINTPTR_MAX) min_vaddr = 0;
    load_bias_ = (base_addr - base_offset) - min_vaddr;

    // Parse section headers for .dynsym and .symtab
    if (ehdr->e_shoff == 0 ||
        ehdr->e_shoff + static_cast<size_t>(ehdr->e_shnum) * ehdr->e_shentsize > file_size_) {
        return false;
    }

    const auto *shdrs = reinterpret_cast<const Elf_Shdr *>(file_base_ + ehdr->e_shoff);
    for (uint16_t i = 0; i < ehdr->e_shnum; ++i) {
        const auto &sh = shdrs[i];
        if (sh.sh_offset + sh.sh_size > file_size_ || sh.sh_entsize == 0) continue;
        if (sh.sh_link >= ehdr->e_shnum) continue;
        const auto &str_sh = shdrs[sh.sh_link];
        if (str_sh.sh_offset + str_sh.sh_size > file_size_) continue;

        if (sh.sh_type == SHT_DYNSYM) {
            dynsym_ = file_base_ + sh.sh_offset;
            dynsym_count_ = sh.sh_size / sizeof(Elf_Sym);
            dynstr_ = reinterpret_cast<const char *>(file_base_ + str_sh.sh_offset);
            dynstr_size_ = str_sh.sh_size;
        } else if (sh.sh_type == SHT_SYMTAB) {
            symtab_ = file_base_ + sh.sh_offset;
            symtab_count_ = sh.sh_size / sizeof(Elf_Sym);
            strtab_ = reinterpret_cast<const char *>(file_base_ + str_sh.sh_offset);
            strtab_size_ = str_sh.sh_size;
        }
    }

    return dynsym_ != nullptr || symtab_ != nullptr;
}

static void *search_table(const void *syms_raw,
                          size_t count,
                          const char *strs,
                          size_t strs_size,
                          uintptr_t bias,
                          std::string_view needle,
                          bool prefix_mode) {
    if (!syms_raw || !strs || count == 0) return nullptr;
    const auto *syms = static_cast<const Elf_Sym *>(syms_raw);
    for (size_t i = 0; i < count; ++i) {
        const auto &sym = syms[i];
        if (sym.st_shndx == SHN_UNDEF || sym.st_value == 0 || sym.st_name >= strs_size) {
            continue;
        }
        const char *sym_name = strs + sym.st_name;
        if (prefix_mode) {
            if (strncmp(sym_name, needle.data(), needle.size()) == 0) {
                return reinterpret_cast<void *>(bias + sym.st_value);
            }
        } else {
            if (strlen(sym_name) == needle.size() &&
                memcmp(sym_name, needle.data(), needle.size()) == 0) {
                return reinterpret_cast<void *>(bias + sym.st_value);
            }
        }
    }
    return nullptr;
}

void *ElfResolver::find_symbol(std::string_view name) const {
    if (void *p = search_table(dynsym_, dynsym_count_, dynstr_, dynstr_size_, load_bias_, name, false)) {
        return p;
    }
    return search_table(symtab_, symtab_count_, strtab_, strtab_size_, load_bias_, name, false);
}

void *ElfResolver::find_symbol_prefix(std::string_view prefix) const {
    if (void *p = search_table(dynsym_, dynsym_count_, dynstr_, dynstr_size_, load_bias_, prefix, true)) {
        return p;
    }
    return search_table(symtab_, symtab_count_, strtab_, strtab_size_, load_bias_, prefix, true);
}

}  // namespace lspn
