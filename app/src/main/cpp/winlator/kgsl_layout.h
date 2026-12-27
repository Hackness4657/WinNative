// Ported from DroidDeck (github.com/Droid-Deck/DroidDeck, PRs #1969 and #1981) via Bannerlator.
#ifndef WINNATIVE_KGSL_LAYOUT_H
#define WINNATIVE_KGSL_LAYOUT_H

#include <stddef.h>

// Register layout per Adreno GPU generation.
// A counter KGSL places outside the CP-protected readable range is never read.
struct wn_kgsl_layout {
    unsigned always_on;     // CP_ALWAYS_ON_COUNTER (19.2 MHz XO clock)
    unsigned cycles;        // RBBM countable that counts GPU core cycles
    unsigned readable_last; // Last register in the CP-readable range starting at 0
};

// A6xx/A7xx: CP_ALWAYS_ON_COUNTER 0x980, RBBM countable 0 = ALWAYS_COUNT, 0x000-0x4ff readable.
static const struct wn_kgsl_layout WN_KGSL_LAYOUT_A7XX = {0x980u, 0u, 0x4ffu};

// A8xx: CP_ALWAYS_ON_COUNTER 0x8e7, RBBM countable 1 = US_ALWAYS_COUNT (0 is NEVER_COUNT),
// 0x000-0x3a3 readable.
static const struct wn_kgsl_layout WN_KGSL_LAYOUT_A8XX = {0x8e7u, 1u, 0x3a3u};

// Top byte of KGSL chip_id: 0x44 on Adreno A8xx (810/825/829/830/840),
// 0x43 or generation number on A6xx/A7xx. Unknown newer generations return NULL safely.
static inline const struct wn_kgsl_layout *wn_kgsl_layout_for(unsigned chip_id) {
    unsigned core = chip_id >> 24;
    if (core == 0x44u) return &WN_KGSL_LAYOUT_A8XX;
    if (core > 0x44u) return NULL;
    return &WN_KGSL_LAYOUT_A7XX;
}

#endif
