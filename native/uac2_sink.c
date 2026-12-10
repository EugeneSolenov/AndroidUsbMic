#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

/* Linux ALSA UAPI definitions for aarch64 (sound/asound.h) */
#define SNDRV_PCM_ACCESS_RW_INTERLEAVED 3
#define SNDRV_PCM_FORMAT_S16_LE 2
#define SNDRV_PCM_SUBFORMAT_STD 0

#define SNDRV_PCM_HW_PARAM_ACCESS 0
#define SNDRV_PCM_HW_PARAM_FORMAT 1
#define SNDRV_PCM_HW_PARAM_SUBFORMAT 2
#define SNDRV_PCM_HW_PARAM_FIRST_MASK 0
#define SNDRV_PCM_HW_PARAM_LAST_MASK 2

#define SNDRV_PCM_HW_PARAM_SAMPLE_BITS 8
#define SNDRV_PCM_HW_PARAM_FRAME_BITS 9
#define SNDRV_PCM_HW_PARAM_CHANNELS 10
#define SNDRV_PCM_HW_PARAM_RATE 11
#define SNDRV_PCM_HW_PARAM_PERIOD_TIME 12
#define SNDRV_PCM_HW_PARAM_PERIOD_SIZE 13
#define SNDRV_PCM_HW_PARAM_PERIOD_BYTES 14
#define SNDRV_PCM_HW_PARAM_PERIODS 15
#define SNDRV_PCM_HW_PARAM_BUFFER_TIME 16
#define SNDRV_PCM_HW_PARAM_BUFFER_SIZE 17
#define SNDRV_PCM_HW_PARAM_BUFFER_BYTES 18
#define SNDRV_PCM_HW_PARAM_TICK_TIME 19
#define SNDRV_PCM_HW_PARAM_FIRST_INTERVAL 8
#define SNDRV_PCM_HW_PARAM_LAST_INTERVAL 19

#define SNDRV_MASK_MAX 256

struct snd_mask {
    uint32_t bits[(SNDRV_MASK_MAX + 31) / 32];
};

struct snd_interval {
    uint32_t min, max;
    uint32_t openmin : 1,
             openmax : 1,
             integer : 1,
             empty : 1;
};

typedef unsigned long snd_pcm_uframes_t;
typedef signed long snd_pcm_sframes_t;

struct snd_pcm_hw_params {
    uint32_t flags;
    struct snd_mask masks[SNDRV_PCM_HW_PARAM_LAST_MASK - SNDRV_PCM_HW_PARAM_FIRST_MASK + 1];
    struct snd_mask mres[5];
    struct snd_interval intervals[SNDRV_PCM_HW_PARAM_LAST_INTERVAL - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL + 1];
    struct snd_interval ires[9];
    uint32_t rmask;
    uint32_t cmask;
    uint32_t info;
    uint32_t msbits;
    uint32_t rate_num;
    uint32_t rate_den;
    snd_pcm_uframes_t fifo_size;
    unsigned char reserved[64];
};

struct snd_pcm_sw_params {
    int tstamp_mode;
    unsigned int period_step;
    unsigned int sleep_min;
    snd_pcm_uframes_t avail_min;
    snd_pcm_uframes_t xfer_align;
    snd_pcm_uframes_t start_threshold;
    snd_pcm_uframes_t stop_threshold;
    snd_pcm_uframes_t silence_threshold;
    snd_pcm_uframes_t silence_size;
    snd_pcm_uframes_t boundary;
    unsigned int proto;
    unsigned int tstamp_type;
    unsigned char reserved[56];
};

struct snd_xferi {
    snd_pcm_sframes_t result;
    void *buf;
    snd_pcm_uframes_t frames;
};

#define SNDRV_PCM_IOCTL_HW_PARAMS     _IOWR('A', 0x11, struct snd_pcm_hw_params)
#define SNDRV_PCM_IOCTL_SW_PARAMS     _IOWR('A', 0x13, struct snd_pcm_sw_params)
#define SNDRV_PCM_IOCTL_PREPARE       _IO('A', 0x40)
#define SNDRV_PCM_IOCTL_WRITEI_FRAMES _IOW('A', 0x50, struct snd_xferi)

static volatile sig_atomic_t g_running = 1;

static void handle_sig(int sig) {
    (void)sig;
    g_running = 0;
}

static void param_init(struct snd_pcm_hw_params *p) {
    memset(p, 0, sizeof(*p));
    for (int i = SNDRV_PCM_HW_PARAM_FIRST_MASK; i <= SNDRV_PCM_HW_PARAM_LAST_MASK; i++) {
        memset(p->masks[i - SNDRV_PCM_HW_PARAM_FIRST_MASK].bits, 0xff, sizeof(p->masks[0].bits));
    }
    for (int i = SNDRV_PCM_HW_PARAM_FIRST_INTERVAL; i <= SNDRV_PCM_HW_PARAM_LAST_INTERVAL; i++) {
        struct snd_interval *iv = &p->intervals[i - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL];
        iv->min = 0;
        iv->max = ~0U;
    }
    p->rmask = ~0U;
    p->cmask = 0;
    p->info = ~0U;
}

static void param_set_mask(struct snd_pcm_hw_params *p, int n, uint32_t bit) {
    struct snd_mask *m = &p->masks[n - SNDRV_PCM_HW_PARAM_FIRST_MASK];
    memset(m->bits, 0, sizeof(m->bits));
    m->bits[bit / 32] = 1U << (bit % 32);
}

static void param_set_int(struct snd_pcm_hw_params *p, int n, uint32_t val) {
    struct snd_interval *iv = &p->intervals[n - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL];
    iv->min = val;
    iv->max = val;
    iv->integer = 1;
}

static int find_uac2_card(void) {
    FILE *f = fopen("/proc/asound/cards", "r");
    if (!f) return -1;
    char line[256];
    int card = -1;
    while (fgets(line, sizeof(line), f)) {
        if (strstr(line, "UAC2") || strstr(line, "uac2")) {
            int num = -1;
            if (sscanf(line, " %d ", &num) == 1 && num >= 0) {
                card = num;
                break;
            }
        }
    }
    fclose(f);
    return card;
}

static ssize_t read_full(int fd, uint8_t *buf, size_t len) {
    size_t got = 0;
    while (got < len && g_running) {
        ssize_t r = read(fd, buf + got, len - got);
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (r == 0) return (ssize_t)got;
        got += (size_t)r;
    }
    return (ssize_t)got;
}

int main(int argc, char **argv) {
    int card = -1;
    uint32_t rate = 48000;
    uint32_t channels = 2;
    uint32_t period_size = 480;
    uint32_t period_count = 4;
    int test_tone = 0;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--card") == 0 && i + 1 < argc) {
            card = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--rate") == 0 && i + 1 < argc) {
            rate = (uint32_t)atoi(argv[++i]);
        } else if (strcmp(argv[i], "--channels") == 0 && i + 1 < argc) {
            channels = (uint32_t)atoi(argv[++i]);
        } else if (strcmp(argv[i], "--period") == 0 && i + 1 < argc) {
            period_size = (uint32_t)atoi(argv[++i]);
        } else if (strcmp(argv[i], "--periods") == 0 && i + 1 < argc) {
            period_count = (uint32_t)atoi(argv[++i]);
        } else if (strcmp(argv[i], "--test-tone") == 0) {
            test_tone = 1;
        }
    }

    signal(SIGINT, handle_sig);
    signal(SIGTERM, handle_sig);
    signal(SIGPIPE, SIG_IGN);

    if (card < 0) {
        for (int tries = 0; tries < 20 && card < 0; tries++) {
            card = find_uac2_card();
            if (card < 0) usleep(100000);
        }
    }
    if (card < 0) {
        fprintf(stderr, "uac2_sink: UAC2 sound card not found in /proc/asound/cards\n");
        return 1;
    }

    char dev_path[64];
    snprintf(dev_path, sizeof(dev_path), "/dev/snd/pcmC%dD0p", card);
    int fd = open(dev_path, O_RDWR | O_NONBLOCK);
    if (fd < 0) {
        fprintf(stderr, "uac2_sink: open(%s) failed: %s\n", dev_path, strerror(errno));
        return 2;
    }

    struct snd_pcm_hw_params hw;
    param_init(&hw);
    param_set_mask(&hw, SNDRV_PCM_HW_PARAM_ACCESS, SNDRV_PCM_ACCESS_RW_INTERLEAVED);
    param_set_mask(&hw, SNDRV_PCM_HW_PARAM_FORMAT, SNDRV_PCM_FORMAT_S16_LE);
    param_set_mask(&hw, SNDRV_PCM_HW_PARAM_SUBFORMAT, SNDRV_PCM_SUBFORMAT_STD);
    param_set_int(&hw, SNDRV_PCM_HW_PARAM_SAMPLE_BITS, 16);
    param_set_int(&hw, SNDRV_PCM_HW_PARAM_FRAME_BITS, 16 * channels);
    param_set_int(&hw, SNDRV_PCM_HW_PARAM_CHANNELS, channels);
    param_set_int(&hw, SNDRV_PCM_HW_PARAM_RATE, rate);
    param_set_int(&hw, SNDRV_PCM_HW_PARAM_PERIOD_SIZE, period_size);
    param_set_int(&hw, SNDRV_PCM_HW_PARAM_PERIODS, period_count);

    if (ioctl(fd, SNDRV_PCM_IOCTL_HW_PARAMS, &hw) < 0) {
        fprintf(stderr, "uac2_sink: HW_PARAMS failed: %s\n", strerror(errno));
        close(fd);
        return 3;
    }

    uint32_t actual_period = hw.intervals[SNDRV_PCM_HW_PARAM_PERIOD_SIZE - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL].min;
    uint32_t actual_periods = hw.intervals[SNDRV_PCM_HW_PARAM_PERIODS - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL].min;
    if (actual_period == 0) actual_period = period_size;
    if (actual_periods == 0) actual_periods = period_count;

    struct snd_pcm_sw_params sw;
    memset(&sw, 0, sizeof(sw));
    sw.tstamp_mode = 0;
    sw.period_step = 1;
    sw.avail_min = actual_period;
    sw.start_threshold = actual_period;
    sw.stop_threshold = (snd_pcm_uframes_t)actual_period * actual_periods;
    sw.xfer_align = 1;

    if (ioctl(fd, SNDRV_PCM_IOCTL_SW_PARAMS, &sw) < 0) {
        fprintf(stderr, "uac2_sink: SW_PARAMS failed: %s\n", strerror(errno));
        close(fd);
        return 4;
    }

    if (ioctl(fd, SNDRV_PCM_IOCTL_PREPARE) < 0) {
        fprintf(stderr, "uac2_sink: PREPARE failed: %s\n", strerror(errno));
        close(fd);
        return 5;
    }

    fprintf(stderr, "uac2_sink: ready on %s (rate=%u ch=%u period=%u periods=%u)\n",
            dev_path, rate, channels, actual_period, actual_periods);
    fflush(stderr);

    size_t frame_bytes = (size_t)channels * 2;
    size_t buf_bytes = (size_t)actual_period * frame_bytes;
    uint8_t *buf = (uint8_t *)malloc(buf_bytes);
    if (!buf) {
        close(fd);
        return 6;
    }

    double phase = 0.0;
    const double phase_inc = 2.0 * 3.14159265358979323846 * 440.0 / (double)rate;
    int test_frames_left = test_tone ? (int)(rate * 3) : 0;

    while (g_running) {
        size_t frames_to_write = actual_period;
        if (test_tone) {
            if (test_frames_left <= 0) break;
            int16_t *samples = (int16_t *)buf;
            for (size_t f = 0; f < actual_period; f++) {
                int16_t s = (int16_t)(sin(phase) * 12000.0);
                phase += phase_inc;
                for (uint32_t c = 0; c < channels; c++) {
                    samples[f * channels + c] = s;
                }
            }
            test_frames_left -= (int)actual_period;
            usleep(10000);
        } else {
            ssize_t r = read_full(STDIN_FILENO, buf, buf_bytes);
            if (r <= 0) break;
            frames_to_write = (size_t)r / frame_bytes;
            if (frames_to_write == 0) continue;
        }

        /* Non-blocking write with short poll:
         * If the PC is not currently recording from the USB mic, f_uac2 buffer fills up.
         * We drop stale frames instead of stalling AudioRecord or failing with EIO.
         */
        size_t offset_frames = 0;
        int retries = 0;
        while (offset_frames < frames_to_write && g_running && retries < 3) {
            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLOUT;
            pfd.revents = 0;

            int pr = poll(&pfd, 1, 15);
            if (pr == 0) {
                /* Host not consuming audio right now; drop this period to keep latency minimal */
                break;
            }
            if (pr < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (pfd.revents & (POLLERR | POLLNVAL)) {
                if (ioctl(fd, SNDRV_PCM_IOCTL_PREPARE) < 0) {
                    if (errno == ENODEV) {
                        g_running = 0;
                    }
                    break;
                }
                retries++;
                continue;
            }

            struct snd_xferi xfer;
            xfer.buf = buf + offset_frames * frame_bytes;
            xfer.frames = frames_to_write - offset_frames;
            xfer.result = 0;

            if (ioctl(fd, SNDRV_PCM_IOCTL_WRITEI_FRAMES, &xfer) < 0) {
                if (errno == EAGAIN) {
                    retries++;
                    continue;
                } else if (errno == EPIPE || errno == ESTRPIPE || errno == EIO) {
                    if (ioctl(fd, SNDRV_PCM_IOCTL_PREPARE) < 0) {
                        if (errno == ENODEV) g_running = 0;
                        break;
                    }
                    retries++;
                    continue;
                } else if (errno == EINTR) {
                    continue;
                } else if (errno == ENODEV) {
                    fprintf(stderr, "uac2_sink: USB gadget disconnected\n");
                    g_running = 0;
                    break;
                } else {
                    fprintf(stderr, "uac2_sink: WRITEI_FRAMES error: %s\n", strerror(errno));
                    break;
                }
            }
            if (xfer.result > 0) {
                offset_frames += (size_t)xfer.result;
            } else {
                break;
            }
        }
    }

    free(buf);
    close(fd);
    return 0;
}
