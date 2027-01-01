#pragma once

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <vector>

namespace jp_ref {

/**
 * 面向免版税参考插件的轻量级自包含 RFC 9639 无损 FLAC 帧解码器（支持 1~8 声道、8/16/24 位、
 * CONSTANT/VERBATIM/FIXED/LPC 与 Rice/Rice2，按源声道布局输出 S16LE 或 F32LE，不执行任何下混）。
 */
class FlacFrameDecoder {
public:
    struct StreamInfo {
        int32_t sampleRate = 0;
        int32_t channels = 0;
        int32_t bitsPerSample = 16;
        int32_t maxBlockSize = 4096;
        bool valid = false;
    };

    struct DecodedFrameMeta {
        int32_t sampleRate = 0;
        int32_t channels = 0;
        int32_t bitsPerSample = 16;
        int32_t frameSamples = 0;
        int32_t bytesWritten = 0;
    };

    void configureStreamInfo(const uint8_t* data, size_t len) {
        if (data == nullptr || len < 34) return;
        const uint8_t* p = data;
        size_t rem = len;
        if (rem >= 4 && p[0] == 'f' && p[1] == 'L' && p[2] == 'a' && p[3] == 'C') {
            p += 4;
            rem -= 4;
            if (rem < 38) return;
            const uint8_t blockType = p[0] & 0x7Fu;
            const uint32_t blockLen = (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]);
            if (blockType != 0 || blockLen < 34 || rem < 4 + 34) return;
            p += 4;
            rem -= 4;
        } else if (rem >= 38 && (p[0] & 0x7Fu) == 0) {
            const uint32_t blockLen = (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]);
            if (blockLen == 34 && rem >= 38) {
                p += 4;
                rem -= 4;
            }
        }
        if (rem < 34) return;
        const int32_t maxBlock = (int32_t(p[2]) << 8) | int32_t(p[3]);
        const uint32_t packed =
            (uint32_t(p[10]) << 24) | (uint32_t(p[11]) << 16) | (uint32_t(p[12]) << 8) | uint32_t(p[13]);
        const int32_t sr = static_cast<int32_t>((packed >> 12) & 0xFFFFFu);
        const int32_t ch = static_cast<int32_t>(((packed >> 9) & 0x7u) + 1u);
        const int32_t bps = static_cast<int32_t>(((packed >> 4) & 0x1Fu) + 1u);
        if (sr > 0 && ch >= 1 && ch <= 8 && bps >= 4 && bps <= 32) {
            streamInfo_.sampleRate = sr;
            streamInfo_.channels = ch;
            streamInfo_.bitsPerSample = bps;
            streamInfo_.maxBlockSize = maxBlock > 0 ? maxBlock : 4096;
            streamInfo_.valid = true;
        }
    }

    void setFallbackFormat(int32_t sampleRate, int32_t channels, int32_t bitsPerSample = 16) {
        if (sampleRate > 0 && streamInfo_.sampleRate <= 0) streamInfo_.sampleRate = sampleRate;
        if (channels >= 1 && channels <= 8 && streamInfo_.channels <= 0) streamInfo_.channels = channels;
        if (bitsPerSample >= 8 && bitsPerSample <= 24) streamInfo_.bitsPerSample = bitsPerSample;
    }

    bool decodePacket(
        const uint8_t* src,
        size_t srcLen,
        uint8_t* dst,
        size_t dstCap,
        bool outputFloat,
        DecodedFrameMeta& outMeta) {
        outMeta = {};
        if (src == nullptr || srcLen < 6 || dst == nullptr || dstCap == 0) return false;
        // 若单包以 fLaC 头开头，则先解析元数据块再定位首帧同步码
        size_t offset = 0;
        if (srcLen >= 42 && src[0] == 'f' && src[1] == 'L' && src[2] == 'a' && src[3] == 'C') {
            offset = 4;
            while (offset + 4 <= srcLen) {
                const bool isLast = (src[offset] & 0x80u) != 0;
                const uint8_t blockType = src[offset] & 0x7Fu;
                const uint32_t blockLen =
                    (uint32_t(src[offset + 1]) << 16) | (uint32_t(src[offset + 2]) << 8) | uint32_t(src[offset + 3]);
                offset += 4;
                if (offset + blockLen > srcLen) return false;
                if (blockType == 0 && blockLen >= 34) {
                    configureStreamInfo(src + offset, blockLen);
                }
                offset += blockLen;
                if (isLast) break;
            }
            if (offset >= srcLen) return false;
        }

        BitReader br(src + offset, srcLen - offset);
        uint32_t syncCode = 0;
        if (!br.readBits(14, syncCode) || syncCode != 0x3FFEu) return false;
        uint32_t reserved0 = 0;
        uint32_t blockingStrategy = 0;
        if (!br.readBits(1, reserved0) || reserved0 != 0) return false;
        if (!br.readBits(1, blockingStrategy)) return false;

        uint32_t bsCode = 0;
        uint32_t srCode = 0;
        uint32_t chAssign = 0;
        uint32_t bpsCode = 0;
        uint32_t reserved1 = 0;
        if (!br.readBits(4, bsCode) || !br.readBits(4, srCode) || !br.readBits(4, chAssign) ||
            !br.readBits(3, bpsCode) || !br.readBits(1, reserved1) || reserved1 != 0) {
            return false;
        }
        if (bsCode == 0 || srCode == 15 || chAssign > 10 || bpsCode == 3 || bpsCode == 7) {
            return false;
        }

        // 跳过 UTF-8 变长帧号/样本号
        uint64_t codedNumber = 0;
        if (!br.readUtf8Number(codedNumber)) return false;

        int32_t blockSize = decodeBlockSize(bsCode, br);
        if (blockSize <= 0 || blockSize > 65535) return false;

        int32_t sampleRate = decodeSampleRate(srCode, br);
        if (sampleRate <= 0) return false;

        int32_t channels = (chAssign <= 7) ? static_cast<int32_t>(chAssign + 1) : 2;
        int32_t bps = decodeBitsPerSample(bpsCode);
        if (bps <= 0) return false;

        uint32_t headerCrc8 = 0;
        if (!br.readBits(8, headerCrc8)) return false;
        (void)headerCrc8;

        for (int32_t ch = 0; ch < channels; ++ch) {
            int32_t subBps = bps;
            if ((chAssign == 8 && ch == 1) || (chAssign == 9 && ch == 0) || (chAssign == 10 && ch == 1)) {
                subBps += 1;
            }
            channelBuffers_[ch].resize(static_cast<size_t>(blockSize));
            if (!decodeSubframe(br, blockSize, subBps, channelBuffers_[ch])) {
                return false;
            }
        }

        br.alignToByte();
        uint32_t footerCrc16 = 0;
        if (!br.readBits(16, footerCrc16)) return false;
        (void)footerCrc16;

        // 立体声声道去相关（精确 RFC 9639 整数算术）
        if (chAssign == 8) {
            for (int32_t i = 0; i < blockSize; ++i) {
                channelBuffers_[1][i] = channelBuffers_[0][i] - channelBuffers_[1][i];
            }
        } else if (chAssign == 9) {
            for (int32_t i = 0; i < blockSize; ++i) {
                channelBuffers_[0][i] = channelBuffers_[0][i] + channelBuffers_[1][i];
            }
        } else if (chAssign == 10) {
            for (int32_t i = 0; i < blockSize; ++i) {
                int64_t mid = channelBuffers_[0][i];
                int64_t side = channelBuffers_[1][i];
                mid = (mid << 1) | (side & 1);
                channelBuffers_[0][i] = (mid + side) >> 1;
                channelBuffers_[1][i] = (mid - side) >> 1;
            }
        }

        const size_t bytesPerSample = outputFloat ? 4u : 2u;
        const size_t totalBytes = static_cast<size_t>(blockSize) * static_cast<size_t>(channels) * bytesPerSample;
        if (totalBytes > dstCap) return false;

        if (outputFloat) {
            auto* outF = reinterpret_cast<float*>(dst);
            const float invScale = 1.0f / static_cast<float>(1LL << (bps - 1));
            size_t idx = 0;
            for (int32_t i = 0; i < blockSize; ++i) {
                for (int32_t ch = 0; ch < channels; ++ch) {
                    outF[idx++] = static_cast<float>(channelBuffers_[ch][i]) * invScale;
                }
            }
        } else {
            auto* out16 = reinterpret_cast<int16_t*>(dst);
            size_t idx = 0;
            const int32_t shift = bps - 16;
            for (int32_t i = 0; i < blockSize; ++i) {
                for (int32_t ch = 0; ch < channels; ++ch) {
                    int64_t s = channelBuffers_[ch][i];
                    if (shift > 0) {
                        s >>= shift;
                    } else if (shift < 0) {
                        s <<= (-shift);
                    }
                    if (s > 32767) s = 32767;
                    if (s < -32768) s = -32768;
                    out16[idx++] = static_cast<int16_t>(s);
                }
            }
        }

        outMeta.sampleRate = sampleRate;
        outMeta.channels = channels;
        outMeta.bitsPerSample = bps;
        outMeta.frameSamples = blockSize;
        outMeta.bytesWritten = static_cast<int32_t>(totalBytes);
        return true;
    }

private:
    class BitReader {
    public:
        BitReader(const uint8_t* data, size_t len) : data_(data), bitLen_(len * 8), bitPos_(0) {}

        bool readBits(int32_t count, uint32_t& out) {
            if (count < 0 || count > 32 || bitPos_ + static_cast<size_t>(count) > bitLen_) return false;
            uint64_t acc = 0;
            int32_t remaining = count;
            while (remaining > 0) {
                const size_t byteIdx = bitPos_ >> 3;
                const int32_t bitOffset = static_cast<int32_t>(bitPos_ & 7);
                const int32_t avail = 8 - bitOffset;
                const int32_t take = std::min(remaining, avail);
                const uint32_t mask = (1u << take) - 1u;
                const uint32_t bits = (uint32_t(data_[byteIdx]) >> (avail - take)) & mask;
                acc = (acc << take) | bits;
                bitPos_ += static_cast<size_t>(take);
                remaining -= take;
            }
            out = static_cast<uint32_t>(acc);
            return true;
        }

        bool readSignedBits(int32_t count, int64_t& out) {
            if (count <= 0 || count > 33) return false;
            uint32_t hi = 0;
            uint32_t lo = 0;
            uint64_t raw = 0;
            if (count <= 32) {
                if (!readBits(count, lo)) return false;
                raw = lo;
            } else {
                if (!readBits(1, hi) || !readBits(32, lo)) return false;
                raw = (uint64_t(hi) << 32) | uint64_t(lo);
            }
            const uint64_t signBit = 1ULL << (count - 1);
            if ((raw & signBit) != 0) {
                out = static_cast<int64_t>(raw | (~((1ULL << count) - 1ULL)));
            } else {
                out = static_cast<int64_t>(raw);
            }
            return true;
        }

        bool readUnary(uint32_t& zeroes) {
            zeroes = 0;
            while (bitPos_ < bitLen_) {
                const size_t byteIdx = bitPos_ >> 3;
                const int32_t bitOffset = static_cast<int32_t>(bitPos_ & 7);
                const uint32_t bit = (uint32_t(data_[byteIdx]) >> (7 - bitOffset)) & 1u;
                bitPos_++;
                if (bit != 0) return true;
                zeroes++;
                if (zeroes > 1u << 20) return false;
            }
            return false;
        }

        bool readUtf8Number(uint64_t& out) {
            uint32_t first = 0;
            if (!readBits(8, first)) return false;
            if ((first & 0x80u) == 0) {
                out = first;
                return true;
            }
            int32_t extra = 0;
            uint32_t mask = 0x40u;
            while ((first & mask) != 0) {
                extra++;
                mask >>= 1;
                if (extra > 6) return false;
            }
            uint64_t v = first & (mask - 1u);
            for (int32_t i = 0; i < extra; ++i) {
                uint32_t b = 0;
                if (!readBits(8, b) || (b & 0xC0u) != 0x80u) return false;
                v = (v << 6) | (b & 0x3Fu);
            }
            out = v;
            return true;
        }

        void alignToByte() {
            const size_t rem = bitPos_ & 7;
            if (rem != 0) bitPos_ += (8 - rem);
        }

    private:
        const uint8_t* data_;
        size_t bitLen_;
        size_t bitPos_;
    };

    int32_t decodeBlockSize(uint32_t code, BitReader& br) const {
        if (code == 1) return 192;
        if (code >= 2 && code <= 5) return 576 << (code - 2);
        if (code == 6) {
            uint32_t v = 0;
            return br.readBits(8, v) ? static_cast<int32_t>(v + 1) : -1;
        }
        if (code == 7) {
            uint32_t v = 0;
            return br.readBits(16, v) ? static_cast<int32_t>(v + 1) : -1;
        }
        if (code >= 8 && code <= 15) return 256 << (code - 8);
        return -1;
    }

    int32_t decodeSampleRate(uint32_t code, BitReader& br) const {
        static constexpr int32_t kRates[12] = {
            0, 88200, 176400, 192000, 8000, 16000, 22050, 24000, 32000, 44100, 48000, 96000
        };
        if (code == 0) return streamInfo_.sampleRate;
        if (code <= 11) return kRates[code];
        if (code == 12) {
            uint32_t khz = 0;
            return br.readBits(8, khz) ? static_cast<int32_t>(khz * 1000u) : -1;
        }
        if (code == 13) {
            uint32_t hz = 0;
            return br.readBits(16, hz) ? static_cast<int32_t>(hz) : -1;
        }
        if (code == 14) {
            uint32_t tens = 0;
            return br.readBits(16, tens) ? static_cast<int32_t>(tens * 10u) : -1;
        }
        return -1;
    }

    int32_t decodeBitsPerSample(uint32_t code) const {
        switch (code) {
            case 0: return streamInfo_.bitsPerSample;
            case 1: return 8;
            case 2: return 12;
            case 4: return 16;
            case 5: return 20;
            case 6: return 24;
            default: return -1;
        }
    }

    bool decodeSubframe(BitReader& br, int32_t blockSize, int32_t bps, std::vector<int64_t>& out) {
        uint32_t pad = 0;
        uint32_t type = 0;
        uint32_t hasWasted = 0;
        if (!br.readBits(1, pad) || pad != 0) return false;
        if (!br.readBits(6, type) || !br.readBits(1, hasWasted)) return false;

        int32_t wastedBits = 0;
        if (hasWasted != 0) {
            uint32_t z = 0;
            if (!br.readUnary(z)) return false;
            wastedBits = static_cast<int32_t>(z + 1);
            if (wastedBits >= bps) return false;
        }
        const int32_t effBps = bps - wastedBits;

        if (type == 0) {
            int64_t c = 0;
            if (!br.readSignedBits(effBps, c)) return false;
            std::fill(out.begin(), out.end(), c);
        } else if (type == 1) {
            for (int32_t i = 0; i < blockSize; ++i) {
                if (!br.readSignedBits(effBps, out[i])) return false;
            }
        } else if (type >= 8 && type <= 12) {
            const int32_t order = static_cast<int32_t>(type - 8);
            if (order > blockSize) return false;
            for (int32_t i = 0; i < order; ++i) {
                if (!br.readSignedBits(effBps, out[i])) return false;
            }
            if (!decodeResidual(br, blockSize, order, out)) return false;
            restoreFixed(order, blockSize, out);
        } else if (type >= 32) {
            const int32_t order = static_cast<int32_t>(type - 31);
            if (order > blockSize || order > 32) return false;
            for (int32_t i = 0; i < order; ++i) {
                if (!br.readSignedBits(effBps, out[i])) return false;
            }
            uint32_t precBits = 0;
            if (!br.readBits(4, precBits) || precBits == 15) return false;
            const int32_t qlpPrec = static_cast<int32_t>(precBits + 1);
            int64_t shiftVal = 0;
            if (!br.readSignedBits(5, shiftVal) || shiftVal < 0) return false;
            int64_t coeffs[32];
            for (int32_t i = 0; i < order; ++i) {
                if (!br.readSignedBits(qlpPrec, coeffs[i])) return false;
            }
            if (!decodeResidual(br, blockSize, order, out)) return false;
            for (int32_t i = order; i < blockSize; ++i) {
                int64_t sum = 0;
                for (int32_t j = 0; j < order; ++j) {
                    sum += coeffs[j] * out[i - 1 - j];
                }
                out[i] += (sum >> shiftVal);
            }
        } else {
            return false;
        }

        if (wastedBits > 0) {
            for (int32_t i = 0; i < blockSize; ++i) {
                out[i] <<= wastedBits;
            }
        }
        return true;
    }

    bool decodeResidual(BitReader& br, int32_t blockSize, int32_t order, std::vector<int64_t>& out) {
        uint32_t method = 0;
        uint32_t partitionOrder = 0;
        if (!br.readBits(2, method) || method > 1) return false;
        if (!br.readBits(4, partitionOrder)) return false;
        const int32_t numPartitions = 1 << partitionOrder;
        if (blockSize % numPartitions != 0) return false;
        const int32_t partSamples = blockSize / numPartitions;
        if (partSamples < order) return false;
        const int32_t paramBits = (method == 0) ? 4 : 5;
        const uint32_t escapeCode = (method == 0) ? 15u : 31u;

        int32_t sampleIdx = order;
        for (int32_t p = 0; p < numPartitions; ++p) {
            const int32_t count = (p == 0) ? (partSamples - order) : partSamples;
            uint32_t riceParam = 0;
            if (!br.readBits(paramBits, riceParam)) return false;
            if (riceParam == escapeCode) {
                uint32_t rawBits = 0;
                if (!br.readBits(5, rawBits)) return false;
                for (int32_t i = 0; i < count; ++i) {
                    if (rawBits == 0) {
                        out[sampleIdx++] = 0;
                    } else {
                        int64_t v = 0;
                        if (!br.readSignedBits(static_cast<int32_t>(rawBits), v)) return false;
                        out[sampleIdx++] = v;
                    }
                }
            } else {
                for (int32_t i = 0; i < count; ++i) {
                    uint32_t q = 0;
                    uint32_t r = 0;
                    if (!br.readUnary(q)) return false;
                    if (riceParam > 0 && !br.readBits(static_cast<int32_t>(riceParam), r)) return false;
                    const uint64_t folded = (uint64_t(q) << riceParam) | uint64_t(r);
                    out[sampleIdx++] = ((folded & 1u) != 0)
                        ? -static_cast<int64_t>((folded >> 1) + 1u)
                        : static_cast<int64_t>(folded >> 1);
                }
            }
        }
        return sampleIdx == blockSize;
    }

    static void restoreFixed(int32_t order, int32_t blockSize, std::vector<int64_t>& s) {
        switch (order) {
            case 0:
                break;
            case 1:
                for (int32_t i = 1; i < blockSize; ++i) s[i] += s[i - 1];
                break;
            case 2:
                for (int32_t i = 2; i < blockSize; ++i) s[i] += 2 * s[i - 1] - s[i - 2];
                break;
            case 3:
                for (int32_t i = 3; i < blockSize; ++i) s[i] += 3 * s[i - 1] - 3 * s[i - 2] + s[i - 3];
                break;
            case 4:
                for (int32_t i = 4; i < blockSize; ++i) {
                    s[i] += 4 * s[i - 1] - 6 * s[i - 2] + 4 * s[i - 3] - s[i - 4];
                }
                break;
            default:
                break;
        }
    }

    StreamInfo streamInfo_;
    std::vector<int64_t> channelBuffers_[8];
};

} // namespace jp_ref
