#include <stdint.h>

extern int printk(const char *fmt, ...);
extern unsigned long kallsyms_lookup_name(const char *name);

/* Exact struct module layout for 4.14.356-openela-rc1-perf-gf623fe3c3acf (size=896) */
struct linux_module {
    uint8_t pad0[0x18];
    char name[56];
    uint8_t pad1[0x150 - 0x18 - 56];
    int (*init)(void);
    uint8_t pad2[0x328 - 0x150 - 8];
    void (*exit)(void);
    uint8_t pad3[896 - 0x328 - 8];
};

struct modversion_info {
    uint64_t crc;
    char name[56];
};

static uint8_t *g_in_it = 0;
static uint8_t *g_out_ot = 0;
static uint8_t *g_ac_hdr = 0;

static uint8_t g_orig_in_type[2];
static uint8_t g_orig_out_type[2];
static uint8_t g_orig_cat;
static int g_patched_in = 0;
static int g_patched_out = 0;
static int g_patched_hdr = 0;

int init_module(void) {
    g_in_it = (uint8_t *)kallsyms_lookup_name("io_in_it_desc");
    g_out_ot = (uint8_t *)kallsyms_lookup_name("io_out_ot_desc");
    g_ac_hdr = (uint8_t *)kallsyms_lookup_name("ac_hdr_desc");

    printk("uac2_winfix: loaded! in_it=%p out_ot=%p ac_hdr=%p\n", g_in_it, g_out_ot, g_ac_hdr);

    /* Validate uac2_input_terminal_descriptor: bLength=17 (0x11), bDescriptorType=0x24, bDescriptorSubtype=0x02 */
    if (g_in_it && g_in_it[0] == 0x11 && g_in_it[1] == 0x24 && g_in_it[2] == 0x02) {
        g_orig_in_type[0] = g_in_it[4];
        g_orig_in_type[1] = g_in_it[5];
        printk("uac2_winfix: io_in_it_desc old wTerminalType=0x%02x%02x -> 0x0201 (Microphone)\n",
               g_in_it[5], g_in_it[4]);
        g_in_it[4] = 0x01;
        g_in_it[5] = 0x02;
        g_patched_in = 1;
    } else if (g_in_it) {
        printk("uac2_winfix: io_in_it_desc unexpected header: %02x %02x %02x\n",
               g_in_it[0], g_in_it[1], g_in_it[2]);
    }

    /* Leave io_out_ot_desc as 0x0300 (Undefined) intentionally so Windows
     * does NOT create a fake Speaker output device and never steals system audio! */
    if (g_out_ot && g_out_ot[0] == 0x0c && g_out_ot[1] == 0x24 && g_out_ot[2] == 0x03) {
        g_orig_out_type[0] = g_out_ot[4];
        g_orig_out_type[1] = g_out_ot[5];
        g_out_ot[4] = 0x00;
        g_out_ot[5] = 0x03;
        g_patched_out = 1;
        printk("uac2_winfix: io_out_ot_desc kept as 0x0300 (Undefined -> no Speaker on Windows)\n");
    }

    /* Validate uac2_ac_header_descriptor: bLength=9 (0x09), bDescriptorType=0x24, bDescriptorSubtype=0x01 */
    if (g_ac_hdr && g_ac_hdr[0] == 0x09 && g_ac_hdr[1] == 0x24 && g_ac_hdr[2] == 0x01) {
        g_orig_cat = g_ac_hdr[5];
        printk("uac2_winfix: ac_hdr_desc old bCategory=0x%02x -> 0x04 (Headset)\n", g_orig_cat);
        g_ac_hdr[5] = 0x04;
        g_patched_hdr = 1;
    } else if (g_ac_hdr) {
        printk("uac2_winfix: ac_hdr_desc unexpected header: %02x %02x %02x\n",
               g_ac_hdr[0], g_ac_hdr[1], g_ac_hdr[2]);
    }

    return 0;
}

void cleanup_module(void) {
    if (g_patched_in && g_in_it) {
        g_in_it[4] = g_orig_in_type[0];
        g_in_it[5] = g_orig_in_type[1];
    }
    if (g_patched_out && g_out_ot) {
        g_out_ot[4] = g_orig_out_type[0];
        g_out_ot[5] = g_orig_out_type[1];
    }
    if (g_patched_hdr && g_ac_hdr) {
        g_ac_hdr[5] = g_orig_cat;
    }
    printk("uac2_winfix: unloaded and restored original UAC2 descriptors\n");
}

__attribute__((section(".gnu.linkonce.this_module"), used))
struct linux_module __this_module = {
    .name = "uac2_winfix",
    .init = init_module,
    .exit = cleanup_module,
};

__attribute__((section("__versions"), used, aligned(8)))
static const struct modversion_info ____versions[] = {
    { 0x9b716c96ULL, "module_layout" },
    { 0x985558a1ULL, "printk" },
    { 0xe007de41ULL, "kallsyms_lookup_name" },
};

__attribute__((section(".modinfo"), used))
static const char __modinfo_license[] = "license=GPL";

__attribute__((section(".modinfo"), used))
static const char __modinfo_desc[] = "description=Fix UAC2 terminal types for Windows USB Audio 2.0";

__attribute__((section(".modinfo"), used))
static const char __modinfo_vermagic[] = "vermagic=4.14.356-openela-rc1-perf-gf623fe3c3acf SMP preempt mod_unload modversions aarch64";

__attribute__((section(".modinfo"), used))
static const char __modinfo_name[] = "name=uac2_winfix";

__attribute__((section(".plt"), used, aligned(16)))
static const uint8_t __plt_stub[1] = { 0 };

__attribute__((section(".init.plt"), used, aligned(1)))
static const uint8_t __init_plt_stub[1] = { 0 };

