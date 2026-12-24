// SPDX-FileCopyrightText: Copyright 2026 AreChen / LSFG4-VK
// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace lsfg4 {

using Ids = std::vector<int>;

enum class Format { rgba8, rg16, r16, r8 };

struct Extent {
    int w;
    int h;

    Extent divided(int x, int y) const { return {(w + x - 1) / x, (h + y - 1) / y}; }
    Extent half() const { return divided(2, 2); }
};

struct ImageDesc {
    Extent size;
    Format format;
};

struct Pass {
    int id;
    Extent groups;
    Ids in;
    Ids out;
};

struct Plan {
    Extent screen{};
    Extent flow{};
    float scale{1.0f};
    int levels{0};
    bool mask{true};
    bool valid{false};

    std::vector<ImageDesc> images;
    std::vector<Pass> steps;
    size_t prepareEnd{0};
    size_t synthBegin{0};

    // External image sentinels.
    static constexpr int source = -2;
    static constexpr int output = -3;

    struct Level {
        int raw{0};
        std::array<Ids, 2> features;
        Ids scratch;
        Ids mv;
        Ids fine;
        Ids a;
        Ids b;
    };

    std::vector<Level> pyramid;
    std::array<int, 2> originals{0, 0};
    std::array<Ids, 2> heads;
    Ids maskData;
    Ids mixed;

    int image(Extent s, Format f = Format::rgba8) {
        const int id = static_cast<int>(images.size());
        images.push_back({s, f});
        return id;
    }

    Ids group(int count, Extent size, Format f = Format::rgba8) {
        Ids ids;
        ids.reserve(static_cast<size_t>(count));
        for (int i = 0; i < count; i++) {
            ids.push_back(image(size, f));
        }
        return ids;
    }

    static Ids slice(const Ids& ids, int start, int length) {
        return Ids(ids.begin() + start, ids.begin() + start + length);
    }

    static Ids join(Ids x, const Ids& y) {
        x.insert(x.end(), y.begin(), y.end());
        return x;
    }

    Plan() = default;

    Plan(Extent size, float fraction, bool useMask)
        : screen(size), flow{}, scale(fraction), mask(useMask) {
        if (!(fraction >= 0.25f && fraction <= 1.0f) || std::min(size.w, size.h) < 128 ||
            std::max(size.w, size.h) > 4096) {
            return;
        }
        flow = {static_cast<int>(std::round(size.w * fraction)),
                static_cast<int>(std::round(size.h * fraction))};
        if (std::min(flow.w, flow.h) < 128) {
            // Clamp up to minimum 128 on shorter axis so aggressive flow scales at 720p/540p still work.
            const float min_scale = 128.0f / static_cast<float>(std::min(size.w, size.h));
            scale = std::clamp(min_scale, 0.25f, 1.0f);
            flow = {static_cast<int>(std::round(size.w * scale)),
                    static_cast<int>(std::round(size.h * scale))};
            if (std::min(flow.w, flow.h) < 128) return;
        }

        // Leave at least two texels on the shorter axis at the coarsest level.
        for (levels = 3; levels < 10 && std::min(flow.w, flow.h) > (1 << (levels + 2)); ++levels) {
        }

        originals = {image(size), image(size)};
        const Extent half = flow.half();
        const Extent quarter = half.half();
        heads = {group(2, half), group(2, half)};
        if (mask) {
            maskData = {image(half, Format::r8), image(half, Format::r16)};
        }
        mixed = group(2, quarter, Format::r16);

        Extent s = flow;
        for (int i = 0; i < levels; i++) {
            Level l{};
            l.raw = image(s);
            const Extent q = s.half().half();
            for (auto& bank : l.features) {
                bank = group(4, q);
            }
            l.mv = group(2, q, Format::rg16);
            if (i < 3) {
                l.fine = group(2, q, Format::rg16);
            }
            l.a = group(2, q, Format::r16);
            l.b = group(2, q, Format::r16);
            pyramid.push_back(std::move(l));
            s = s.half();
        }

        s = half;
        pyramid.resize(static_cast<size_t>(levels + 2));
        for (int i = 0; i < levels + 2; i++, s = s.half()) {
            pyramid[static_cast<size_t>(i)].scratch = group(i == 0 ? 4 : 8, s);
        }
        valid = true;
    }

    void emit(int kernel, Ids from, Ids to) {
        const Extent e =
            to.at(0) == output ? screen : images.at(static_cast<size_t>(to.at(0))).size;
        Extent g = e.divided(8, 4);
        if ((kernel >= 416 && kernel <= 421) || (kernel >= 427 && kernel <= 431)) {
            g = e.divided(8, 8);
        }
        if (kernel == 401 || kernel == 403) {
            g = screen.divided(64, 64);
        }
        if (kernel == 402) {
            g = flow.divided(512, 512);
        }
        if (kernel == 404) {
            g = screen.divided(16, 16);
        }
        steps.push_back({kernel, g, std::move(from), std::move(to)});
    }

    void build(int cur) {
        steps.clear();
        if (!valid || (cur != 0 && cur != 1)) return;
        const int prev = 1 - cur;

        Ids first{originals[static_cast<size_t>(cur)]};
        Ids tail;
        for (int i = 0; i < levels; i++) {
            (i < 7 ? first : tail).push_back(pyramid[static_cast<size_t>(i)].raw);
        }
        emit(401, {source}, first);
        if (!tail.empty()) {
            emit(402, {pyramid[6].raw}, tail);
        }

        const auto tmp = [&](int i, int n, int start = 0) {
            return slice(pyramid.at(static_cast<size_t>(i)).scratch, start, n);
        };

        for (int i = levels - 1; i >= 0; i--) {
            auto& l = pyramid[static_cast<size_t>(i)];
            Ids head = i ? tmp(i, 2, 4) : heads[static_cast<size_t>(cur)];
            emit(416, {l.raw}, tmp(i, 2));
            emit(417, tmp(i, 2), tmp(i, 2, 2));
            emit(418, tmp(i, 4), head);
            emit(419, head, tmp(i + 1, 4));
            emit(420, join(head, tmp(i + 1, 4)), tmp(i + 1, 4, 4));
            emit(421, tmp(i + 1, 4, 4), l.features[static_cast<size_t>(cur)]);
        }
        prepareEnd = steps.size();

        if (mask) {
            emit(427, join(heads[static_cast<size_t>(prev)], heads[static_cast<size_t>(cur)]),
                 tmp(0, 2));
            emit(428, join(tmp(0, 2), {maskData[1]}), tmp(1, 2, 2));
            emit(429, tmp(1, 2, 2), tmp(1, 2));
            emit(430, tmp(1, 2), tmp(1, 2, 2));
            emit(431, tmp(1, 2, 2), maskData);
        }

        for (int i = levels - 1; i >= 0; i--) {
            auto& l = pyramid[static_cast<size_t>(i)];
            auto& coarse = pyramid[static_cast<size_t>(i + 1)];
            const int a = i + 1;
            const int b = i + 2;
            auto pair = [&](int dir) {
                return join(l.features[static_cast<size_t>(prev ^ dir)],
                            l.features[static_cast<size_t>(cur ^ dir)]);
            };

            for (int d = 0; d < 2; d++) {
                const Ids prior = i + 1 < levels ? Ids{coarse.mv[static_cast<size_t>(d)]} : Ids{};
                emit(405, join(pair(d), prior), tmp(a, 3));
                emit(406, tmp(a, 3), tmp(b, 4));
                emit(407, tmp(b, 4), tmp(b, 4, 4));
                emit(408, tmp(b, 4, 4), tmp(b, 4));
                emit(409, tmp(b, 4), tmp(b, 4, 4));
                emit(432, tmp(b, 4, 4), tmp(a, 4));
                emit(410, join(tmp(a, 4), prior), {l.mv[static_cast<size_t>(d)]});
            }

            if (i < 3) {
                for (int d = 0; d < 2; d++) {
                    const Ids prior = i < 2 ? Ids{coarse.fine[static_cast<size_t>(d)]} : Ids{};
                    emit(411, join(pair(d), prior), tmp(a, 4));
                    emit(412, tmp(a, 4), tmp(b, 4));
                    emit(413, tmp(b, 4), tmp(b, 4, 4));
                    emit(414, tmp(b, 4, 4), tmp(b, 4));
                    emit(432, tmp(b, 4), tmp(a, 4));
                    emit(415, join(tmp(a, 4), prior), {l.fine[static_cast<size_t>(d)]});
                }
            }

            for (int d = 0; d < 2; d++) {
                Ids in = pair(d);
                in.push_back(l.mv[static_cast<size_t>(d)]);
                if (i < 3) {
                    in.push_back(l.fine[static_cast<size_t>(d)]);
                }
                emit(422, std::move(in), tmp(a, 2));
                emit(423, tmp(a, 2), tmp(b, 2));
                emit(424, tmp(b, 2), tmp(b, 2, 2));
                emit(425, tmp(b, 2, 2), tmp(b, 2));
                emit(432, tmp(b, 2), tmp(a, 2));
                Ids u = tmp(a, 2);
                if (i + 1 < levels) {
                    u.push_back(coarse.a[static_cast<size_t>(d)]);
                    u.push_back(coarse.b[static_cast<size_t>(d)]);
                }
                emit(426, std::move(u),
                     {l.a[static_cast<size_t>(d)], l.b[static_cast<size_t>(d)]});
            }
        }

        auto& l = pyramid.front();
        emit(403, join(l.fine, l.b), mixed);
        synthBegin = steps.size();

        Ids inputs = {originals[static_cast<size_t>(prev)], originals[static_cast<size_t>(cur)]};
        for (const auto& v : {l.mv, l.fine, l.a, l.b, mixed}) {
            inputs = join(std::move(inputs), v);
        }
        if (mask) {
            inputs.push_back(maskData.front());
        }
        emit(404, std::move(inputs), {output});
    }
};

} // namespace lsfg4
