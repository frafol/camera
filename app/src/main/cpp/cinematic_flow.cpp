// Pyramidal coarse-to-fine block-matching optical flow for the
// Cinematic offline renderer. Identical algorithm to the Kotlin
// fallback in CinematicRedesign.estimateFlow: 5x5 candidate search
// around the propagated offset at quarter/half/full resolution with
// early-terminated SAD, replacing the old exhaustive (2r+1)^2
// full-resolution Kotlin search (441 candidates per block).
#include <jni.h>
#include <algorithm>
#include <cmath>
#include <vector>

namespace {

struct Plane {
    std::vector<float> data;
    int width;
    int height;
};

Plane downsample(const Plane& src) {
    Plane out;
    out.width = std::max(1, src.width / 2);
    out.height = std::max(1, src.height / 2);
    out.data.resize((size_t)out.width * out.height);
    for (int y = 0; y < out.height; y++) {
        int sy = std::min(y * 2, src.height - 1);
        int sy1 = std::min(sy + 1, src.height - 1);
        for (int x = 0; x < out.width; x++) {
            int sx = std::min(x * 2, src.width - 1);
            int sx1 = std::min(sx + 1, src.width - 1);
            out.data[(size_t)y * out.width + x] = 0.25f * (
                src.data[(size_t)sy * src.width + sx] +
                src.data[(size_t)sy * src.width + sx1] +
                src.data[(size_t)sy1 * src.width + sx] +
                src.data[(size_t)sy1 * src.width + sx1]);
        }
    }
    return out;
}

}  // namespace

extern "C" JNIEXPORT jfloatArray JNICALL
Java_it_frafol_camera_CinematicNativeFlow_nativeEstimate(
    JNIEnv* env, jobject /*thiz*/, jfloatArray fromArray,
    jfloatArray toArray, jint width, jint height, jint blockSize,
    jint searchRadius) {
    if (width <= 0 || height <= 0 || blockSize <= 0) return nullptr;
    const size_t size = (size_t)width * height;
    if ((size_t)env->GetArrayLength(fromArray) < size ||
        (size_t)env->GetArrayLength(toArray) < size) {
        return nullptr;
    }
    std::vector<Plane> fromLevels;
    std::vector<Plane> toLevels;
    fromLevels.push_back(Plane{std::vector<float>(size), width, height});
    toLevels.push_back(Plane{std::vector<float>(size), width, height});
    env->GetFloatArrayRegion(fromArray, 0, (jsize)size,
                             fromLevels[0].data.data());
    env->GetFloatArrayRegion(toArray, 0, (jsize)size,
                             toLevels[0].data.data());
    while (fromLevels.size() < 3 &&
           std::min(fromLevels.back().width,
                    fromLevels.back().height) > 64) {
        fromLevels.push_back(downsample(fromLevels.back()));
        toLevels.push_back(downsample(toLevels.back()));
    }
    const int bw = std::max(1, (width + blockSize - 1) / blockSize);
    const int bh = std::max(1, (height + blockSize - 1) / blockSize);
    std::vector<float> out((size_t)bw * bh * 3 + 2, 0.0f);
    double confSum = 0.0;
    double residualSum = 0.0;
    const int levels = (int)fromLevels.size();
    for (int by = 0; by < bh; by++) {
        for (int bx = 0; bx < bw; bx++) {
            const int x0 = bx * blockSize;
            const int y0 = by * blockSize;
            int offsetX = 0;
            int offsetY = 0;
            float best = 1e30f;
            float second = 1e30f;
            for (int level = levels - 1; level >= 0; level--) {
                const Plane& lf = fromLevels[level];
                const Plane& lt = toLevels[level];
                const int scale = 1 << level;
                const int lx0 = x0 / scale;
                const int ly0 = y0 / scale;
                const int lBlock = std::max(4, blockSize / scale);
                const int step = (level == 0) ? 2 : 1;
                const int reach = (level == levels - 1)
                    ? std::max(2, searchRadius / scale + 1)
                    : 2;
                float levelBest = 1e30f;
                float levelSecond = 1e30f;
                int levelBestDx = offsetX;
                int levelBestDy = offsetY;
                for (int oy = -reach; oy <= reach; oy++) {
                    for (int ox = -reach; ox <= reach; ox++) {
                        const int candX = offsetX + ox * scale;
                        const int candY = offsetY + oy * scale;
                        if (std::abs(candX) > searchRadius + scale ||
                            std::abs(candY) > searchRadius + scale) {
                            continue;
                        }
                        const int tx0 = lx0 + candX / scale;
                        const int ty0 = ly0 + candY / scale;
                        float sad = 0.0f;
                        int samples = 0;
                        const float abort = levelBest * 64.0f;
                        bool aborted = false;
                        for (int y = 0; y < lBlock && ly0 + y < lf.height && !aborted;
                             y += step) {
                            const int ty = ty0 + y;
                            if (ty < 0 || ty >= lt.height) continue;
                            const float* fromRow =
                                &lf.data[(size_t)(ly0 + y) * lf.width + lx0];
                            const float* toRow =
                                &lt.data[(size_t)ty * lt.width];
                            for (int x = 0; x < lBlock && lx0 + x < lf.width;
                                 x += step) {
                                const int tx = tx0 + x;
                                if (tx < 0 || tx >= lt.width) continue;
                                sad += std::fabs(fromRow[x] - toRow[tx]);
                                samples++;
                                if (sad > abort && samples > 8) {
                                    aborted = true;
                                    break;
                                }
                            }
                        }
                        if (samples < 8) continue;
                        const float score = sad / (float)samples +
                            0.0015f * (float)(std::abs(candX) +
                                              std::abs(candY));
                        if (score < levelBest) {
                            levelSecond = levelBest;
                            levelBest = score;
                            levelBestDx = candX;
                            levelBestDy = candY;
                        } else if (score < levelSecond) {
                            levelSecond = score;
                        }
                    }
                }
                offsetX = levelBestDx;
                offsetY = levelBestDy;
                if (level == 0) {
                    best = levelBest;
                    second = levelSecond;
                }
            }
            const float uniqueness =
                (second < 1e29f && second > 1e-6f)
                    ? std::clamp(1.0f - best / second, 0.0f, 1.0f)
                    : 0.0f;
            const float conf = std::clamp(
                (0.25f + 0.75f * uniqueness) * std::exp(-best * 14.0f),
                0.0f, 1.0f);
            const size_t index = ((size_t)by * bw + bx) * 3;
            out[index] = (float)offsetX;
            out[index + 1] = (float)offsetY;
            out[index + 2] = conf;
            confSum += conf;
            residualSum += best;
        }
    }
    const double blocks = std::max(1, bw * bh);
    out[(size_t)bw * bh * 3] = (float)(confSum / blocks);
    out[(size_t)bw * bh * 3 + 1] = (float)(residualSum / blocks);
    jfloatArray result = env->NewFloatArray((jsize)out.size());
    if (result == nullptr) return nullptr;
    env->SetFloatArrayRegion(result, 0, (jsize)out.size(), out.data());
    return result;
}
