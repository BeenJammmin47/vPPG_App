
#include <jni.h>
#include <vector>
#include <cmath>
#include "vppg_dsp.h"
#include <android/log.h>

#define LOG_TAG "vPPG_CPP"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

constexpr double PI = 3.14159265358979323846;

// test native function to validate functionality before implementing the camera.
extern "C"
JNIEXPORT jint JNICALL
Java_com_example_ece420_1vppg_MainActivity_testNative(
        JNIEnv* env,
        jobject thiz) {

    const double fps = 30.0;
    const int N = 600; // 20 second test

    std::vector<double> signal(N);

    //simulate 90 BPM heart rate
    double frequency = 90.0 / 60.0;

    for (int i = 0; i < N; i++){
        double t = i / fps;
        signal[i] = 125.0 + 10.0 * sin(2.0 * PI * frequency * t);
    }

    BPMResult result = calculateBPM(signal, fps);
    return static_cast<jint>(std::round(result.bpm));
}

// receive weighted RGB intensity
extern "C"
JNIEXPORT void JNICALL
Java_com_example_ece420_1vppg_MainActivity_addSamples(
        JNIEnv* env,
        jobject thiz,
        jdoubleArray intensities){

    if (intensities == nullptr) return;

    jsize length = env->GetArrayLength(intensities);
    if (length != 5) return;

    std::vector<double> roiIntensities(length);
    env->GetDoubleArrayRegion(intensities, 0, length, roiIntensities.data());

    addIntensitySamples(roiIntensities);
}

// return latest result to Java
extern "C"
JNIEXPORT jdoubleArray JNICALL
Java_com_example_ece420_1vppg_MainActivity_getLatestResult(
        JNIEnv* env,
        jobject thiz) {

    // get latest result from the DSP file
    FinalResult result = getLatestResult();

    // convert the struct into an array of 5 doubles
    jdouble values[5] = {
            result.bpm,
            result.confidence,
            static_cast<jdouble>(result.selectedROI),
            result.snr,
            result.valid ? 1.0 : 0.0
    };

    // allocate Java double array
    jdoubleArray output = env->NewDoubleArray(5);

    if (output == nullptr) {
        return nullptr;
    }

    // copy the C++ values into the array
    env->SetDoubleArrayRegion(output, 0, 5, values);

    return output;
}

// clear the 15 s intensity buffers and the last result (called when Start is pressed)
extern "C"
JNIEXPORT void JNICALL
Java_com_example_ece420_1vppg_MainActivity_resetBuffers(
        JNIEnv* env,
        jobject thiz) {

    resetIntensityBuffer();
}
