// Regression for the Sword of Xolan tombstone: patch_module_got+2248 used to
// dereference an invalid PT_DYNAMIC address before checking /proc/self/maps.
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <sys/mman.h>
#include <unistd.h>

#include "../app/src/main/cpp/time_hooks.cpp"

namespace {

int failures = 0;

void check(bool condition, const char* message) {
    std::printf("%s %s\n", condition ? "ok  " : "FAIL", message);
    if (!condition) ++failures;
}

} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    const std::size_t page = static_cast<std::size_t>(sysconf(_SC_PAGESIZE));
    auto* header = static_cast<std::uint8_t*>(
            mmap(nullptr, page, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    auto* dynamic = static_cast<std::uint8_t*>(
            mmap(nullptr, page, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    check(header != MAP_FAILED && dynamic != MAP_FAILED, "test pages mapped");
    if (header == MAP_FAILED || dynamic == MAP_FAILED) return 1;

    std::memset(header, 0, page);
    auto* elf = reinterpret_cast<Elf64_Ehdr*>(header);
    elf->e_ident[0] = 0x7f;
    elf->e_ident[1] = 'E';
    elf->e_ident[2] = 'L';
    elf->e_ident[3] = 'F';
    elf->e_ident[EI_CLASS] = ELFCLASS64;
    elf->e_phoff = sizeof(Elf64_Ehdr);
    elf->e_phnum = 2;
    elf->e_phentsize = sizeof(Elf64_Phdr);
    auto* programs = reinterpret_cast<Elf64_Phdr*>(header + sizeof(Elf64_Ehdr));
    programs[0].p_type = PT_LOAD;
    programs[0].p_vaddr = 0;
    programs[1].p_type = PT_DYNAMIC;
    programs[1].p_vaddr = reinterpret_cast<uintptr_t>(dynamic) -
                          reinterpret_cast<uintptr_t>(header);
    programs[1].p_memsz = 4 * sizeof(Elf64_Dyn);

    std::vector<yinetsu::MapEntry> maps;
    yinetsu::MapEntry executable;
    executable.start = reinterpret_cast<uintptr_t>(header);
    executable.end = executable.start + page;
    executable.offset = 0;
    executable.readable = true;
    executable.executable = true;
    executable.path = "/data/app/com.example/libtarget.so";
    maps.push_back(executable);
    yinetsu::MapEntry inaccessible = executable;
    inaccessible.start = reinterpret_cast<uintptr_t>(dynamic);
    inaccessible.end = inaccessible.start + page;
    inaccessible.offset = programs[1].p_vaddr;
    inaccessible.readable = false;
    inaccessible.executable = false;
    maps.push_back(inaccessible);

    // The old implementation crashed here while reading Elf64_Dyn. Both the
    // direct parser and its production caller must now reject the module.
    yinetsu::ElfModuleInfo parsed = yinetsu::parse_elf_module(executable, maps);
    check(!parsed.valid, "unreadable PT_DYNAMIC is rejected without SIGSEGV");
    check(yinetsu::patch_module_got(executable, maps) == 0,
          "patch_module_got skips the malformed module");

    auto* got = static_cast<uintptr_t*>(
            mmap(nullptr, page, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    check(got != MAP_FAILED, "dedicated GOT page mapped");
    if (got == MAP_FAILED) return 1;
    *got = 0;
    std::vector<yinetsu::MapEntry> live = yinetsu::read_self_maps();
    check(yinetsu::patch_got_slot(reinterpret_cast<uintptr_t>(got),
                                  0x12345678ULL, live),
          "GOT write succeeds through process_vm_writev");
    check(*got == 0x12345678ULL, "GOT contains the requested hook address");

    // Make the real slot read-only and prove the original page permissions
    // are restored after the write, not replaced by generic PROT_READ.
    const uintptr_t got_page = reinterpret_cast<uintptr_t>(got);
    check(mprotect(reinterpret_cast<void*>(got_page), page, PROT_READ) == 0,
          "GOT page changed to read-only");
    live = yinetsu::read_self_maps();
    check(yinetsu::patch_got_slot(reinterpret_cast<uintptr_t>(got),
                                  0x87654321ULL, live),
          "read-only GOT page is patched safely");
    check(*got == 0x87654321ULL, "second GOT value landed");
    live = yinetsu::read_self_maps();
    bool restored = false;
    for (const yinetsu::MapEntry& entry : live) {
        if (reinterpret_cast<uintptr_t>(got) >= entry.start &&
            reinterpret_cast<uintptr_t>(got) < entry.end) {
            restored = entry.readable && !entry.writable && !entry.executable;
            break;
        }
    }
    check(restored, "original GOT page protection restored");

    mprotect(reinterpret_cast<void*>(got_page), page, PROT_READ | PROT_WRITE);
    munmap(got, page);
    munmap(header, page);
    munmap(dynamic, page);
    std::printf("TIME HOOKS SAFETY %s\n", failures == 0 ? "OK 10/10" : "FAILED");
    return failures == 0 ? 0 : 1;
}
