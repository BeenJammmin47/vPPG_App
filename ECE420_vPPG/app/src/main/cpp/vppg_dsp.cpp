//
// Created by rando on 11/8/2026.
//

#include "vppg_dsp.h"
#include "kissfft/kiss_fft.h"

#include <vector>
#include <cmath>
#include <cstdlib>
#include <android/log.h>
#include <algorithm>
#include <random>

constexpr double PI = 3.14159265358979323846;
constexpr int FPS = 30;                             // camera sits around 29.8-29.9 FPS
constexpr int BUFFER_SECONDS = 15;                  // buffer contains 15 seconds of data
constexpr int UPDATE_SECONDS = 5;                   // update the BPM estimate every 5 seconds
constexpr int BUFFER_SIZE = BUFFER_SECONDS * FPS;   // 450 size circBuffer
constexpr int UPDATE_SIZE = UPDATE_SECONDS * FPS;   // update every 150 elements
constexpr int NUM_ROIS = 5;                         // 5 ROIs
constexpr double MIN_SNR = -3.0;                    // minimum acceptable SNR
constexpr double MAX_SNR = 10.0;                    // maximum SNR threshold

// constexpr for ROI degradation test
constexpr bool DEGRADE_TEST = false;
constexpr bool DEGRADED_ROIS[NUM_ROIS] = {false, true, true, true, true};
// random noise generator
static std::mt19937 generator(420);
static std::normal_distribution<double> noise(0.0, 5.0);

// 4th order butterworth filter using second-order-sections coefficients
// to bandpass filter signals from 40/60 to 210/60.
// entries in each row represent b0, b1, b2, a0, a1, a2
// y[n] = b0 x[n] + b1 x[n-1] + b2 x[n-2] - a1 y[n-1] - a2 y[n-2]
// a0 = 1 for all 4 rows
constexpr double SOS[4][6] = {
        {0.00396868035448, 0.00793736070895, 0.00396868035448, 1.0, -1.21546834739, 0.42647830895},
        {1.0, 2.0, 1.0, 1.0, -1.28405026094, 0.69949124443},
        {1.0, -2.0, 1.0, 1.0, -1.71607640953, 0.74732033811},
        {1.0, -2.0, 1.0, 1.0, -1.90578276169, 0.925608141463}
};

// current writeIndex for circBuffer
static int writeIndex = 0;
// amount of samples in the circBuffer, keeps track of circBuffer fill state
static int sampleCount = 0;
// amont of samples since the last update, update estimate every UPDATE_SIZE
static int samplesSinceUpdate = 0;
// flag to check whether we have calculated the first DSP
static bool firstEstimate = false;
// flag to check if we should trigger DSP
static bool trigDSP = false;

// most recent result
static FinalResult latestResult = {0.0, 0.0, 0.0, -1, false};

// create a 2d vector of 5 buffers of size BUFFER_SIZE filled with zeros
static std::vector<std::vector<double>> circBuffers(5, std::vector<double>(BUFFER_SIZE, 0.0));

BPMResult calculateBPM (const std::vector<double>& signal, double fps){

    // set bpm results to 0 bpm and 0 snr
    BPMResult result = {0.0, 0.0};

    // collect signal size and check if it and fps are big enough
    int N = static_cast<int>(signal.size());
    if (N < 2 || fps <= 0.0){
        return result;
    }

    // calculate mean (DC offset)
    double mean = 0.0;
    for (int i = 0; i < N; i++){
        mean += signal[i];
    }
    mean = mean / N;

    // DC removal
    std::vector<double> dcRemoved(N);
    for (int i = 0; i < N; i++){
        dcRemoved[i] = signal[i] - mean;
    }

    // apply filter
    std::vector<double> filtered = bandPassFilter(dcRemoved, fps);

    // apply Hamming window
    std::vector<kiss_fft_cpx> input(N);
    std::vector<kiss_fft_cpx> output(N);
    for (int i = 0; i < N; i++){
        double window = 0.54 - 0.46 * cos(2.0 * PI * i / (N - 1));
        input[i].r = static_cast<kiss_fft_scalar>(filtered[i] * window);
        input[i].i = 0;
    }

    // perform KISS FFT
    kiss_fft_cfg cfg = kiss_fft_alloc(N, 0, nullptr, nullptr);
    if (cfg == nullptr){
        return result;
    }

    kiss_fft(cfg, input.data(), output.data());
    free(cfg);

    // find strongest peak
    double maxPower = 0.0;
    int peakBin = 0;

    // create a power spectrum for confidence calculations
    std::vector<double> powerSpectrum(N / 2 + 1, 0.0);

    for (int k = 0; k <= N / 2; k++){
        double frequency = k * fps / N;
        double bpm = frequency * 60.0;

        if (bpm < 40.0 || bpm > 210.0){
            continue;
        }

        double real = output[k].r;
        double imag = output[k].i;

        double power = real * real + imag * imag;
        powerSpectrum[k] = power;

        if (power > maxPower){
            maxPower = power;
            peakBin = k;
        }
    }

    if (peakBin == 0){
        return result;
    }

    // collect signal power and noise power to use for snr calculation
    double signalPower = 0.0;
    double noisePower = 0.0;
    for (int k = 0; k <= N / 2; k++){

        // calculate current bin BPM and continue if it is not relevant
        double binBPM = 60.0 * k * fps / N;
        if (binBPM < 40 || binBPM > 210) continue;

        // check if within one bin of peakBin. Add to signalPower if true, else add to noisePower
        if (std::abs(k - peakBin) <= 1)
            signalPower += powerSpectrum[k];
        else
            noisePower += powerSpectrum[k];
    }

    // FFT Bin to BPM
    result.bpm = 60.0 * peakBin * fps / N;

    // avoid dividing by 0
    if (signalPower > 0.0 && noisePower > 0.0) {
        // snr calculation: 10 * log(signalPower/noisePower)
        // produces a snr in dB
        result.snr = 10 * std::log10(signalPower / noisePower);
    }

    return result;
}

void addIntensitySamples(const std::vector<double>& intensities){

    // exit the function if we don't receive 5 valid intensity buffers
    if (intensities.size() != NUM_ROIS) return;

    for (int roi = 0; roi < NUM_ROIS; roi++){

        double intensity = intensities[roi];

        // replace actual ROI with corrupted signal for ROI degradation test
        if (DEGRADE_TEST && DEGRADED_ROIS[roi]){
            intensity = 100.0 + noise(generator);
        }

        // write the intensity onto the buffer
        circBuffers[roi][writeIndex] = intensity;
    }

    // set trigDSP to false. set it to true later if a DSP condition is met
    trigDSP = false;

    // increment writeIndex, resetting to 0 as needed
    if (writeIndex >= BUFFER_SIZE - 1)
        writeIndex = 0;
    else
        writeIndex++;

    // increment sampleCounter to keep track of circBuffers fill status
    if (sampleCount < BUFFER_SIZE)
        sampleCount++;
    // now check if circBuffers is actually full
    // make this a separate if statement to make sure 449 -> 450 edge case doesn't trigger
    if (sampleCount < BUFFER_SIZE)
        return;

    // check if circBuffers is full and first BPM has been calculated
    if (sampleCount == BUFFER_SIZE && firstEstimate == false){
        // set first BPM flag to true, set DSP calc flag to true, and reset sample update counter
        firstEstimate = true;
        trigDSP = true;
        samplesSinceUpdate = 0;
    }
    else {
        // otherwise, update samplesSinceUpdate
        samplesSinceUpdate++;

        // check if there is enough samples to update BPM and trigger DSP
        if (samplesSinceUpdate == UPDATE_SIZE) {
            trigDSP = true;
            samplesSinceUpdate = 0;
        }
    }

    // if trigger DSP is true, reorder the circular buffer into an easy-to-read vector
    if (trigDSP){

        // create an ordered 2d buffer
        std::vector<std::vector<double>> orderedBuffers(5, std::vector<double>(BUFFER_SIZE, 0.0));

        // write onto the ordered buffer
        for (int roi = 0; roi < NUM_ROIS; roi++){
            for (int i = 0; i < BUFFER_SIZE; i++){
                int circBufferIndex = (writeIndex + i) % BUFFER_SIZE;
                orderedBuffers[roi][i] = circBuffers[roi][circBufferIndex];
            }
        }

        // create a struct of 5 BPM estimates and snr to be filled from each ROI
        std::vector<BPMResult> BPMEstimates(NUM_ROIS);

        // iterate through 5 ROIs and feed each one into calculateBPM
        for (int roi = 0; roi < NUM_ROIS; roi++){
            BPMEstimates[roi] = calculateBPM(orderedBuffers[roi], FPS);
        }

        // vector representing how many ROIs agree with each individual ROI
        std::vector<int> agreementCount(NUM_ROIS, 0);

        // do ROI agreement counting
        for (int roi = 0; roi < NUM_ROIS; roi++){
            //roi2 is the signal we are comparing to the current roi
            for (int roi2 = 0; roi2 < NUM_ROIS; roi2++){

                // don't compare to itself
                if (roi2 == roi) continue;

                // check BPM validity
                if (BPMEstimates[roi].bpm < 40 || BPMEstimates[roi].bpm > 210 ||
                        BPMEstimates[roi2].bpm < 40 || BPMEstimates[roi2].bpm > 210){
                    continue;
                }

                // check SNR validity
                if (!std::isfinite(BPMEstimates[roi].snr) ||
                    !std::isfinite(BPMEstimates[roi2].snr) ||
                    BPMEstimates[roi].snr <= MIN_SNR || BPMEstimates[roi2].snr <= MIN_SNR)
                    continue;

                // consider ROI agreement if difference is less than 8 bpm
                if (std::abs(BPMEstimates[roi].bpm - BPMEstimates[roi2].bpm) <= 8.0)
                    agreementCount[roi]++;
            }
        }

        // find the ROI with the most agreements. break ties using SNR
        int bestROI = -1;
        int maxAgreement = -1;
        double bestSNR = MIN_SNR - 1e-9;

        for (int roi = 0; roi < NUM_ROIS; roi++){

            // only use quality BPM and SNR
            if (BPMEstimates[roi].bpm < 40 ||
            BPMEstimates[roi].bpm > 210 ||
            BPMEstimates[roi].snr <= MIN_SNR ||
            !std::isfinite(BPMEstimates[roi].snr)){
                continue;
            }

            // prioritize ROI agreement no matter SNR
            // if there is an ROI agreement tie, break it using SNR
            if (agreementCount[roi] > maxAgreement ||
                    (agreementCount[roi] == maxAgreement && BPMEstimates[roi].snr > bestSNR)){
                bestROI = roi;
                maxAgreement = agreementCount[roi];
                bestSNR = BPMEstimates[roi].snr;
            }
        }

        // write onto latestResult
        if (bestROI != -1 && maxAgreement >= 1){
            latestResult.bpm = BPMEstimates[bestROI].bpm;
            latestResult.snr = BPMEstimates[bestROI].snr;
            latestResult.selectedROI = bestROI + 1;
            latestResult.valid = true;

            // normalize SNR to a score between 0 and 1. Calibrated to maximum of 10 dB through tests
            double snrScore = std::max(0.0, std::min(1.0, (latestResult.snr - MIN_SNR) / (MAX_SNR - MIN_SNR)));
            // calculate agreement score between 0 and 1
            double agreementScore = static_cast<double>(maxAgreement) / (NUM_ROIS - 1);
            // calculate confidence percentage. 50% weighted snrScore, 50% weighted agreementScore
            latestResult.confidence = 100.0 * (0.50 * snrScore + 0.50 * agreementScore);
        }
        else {
            latestResult = {0.0, 0.0, 0.0, -1, false};
        }
    }
}

void resetIntensityBuffer(){

    // reset circular buffers to 0
    for (int roi = 0; roi < NUM_ROIS; roi++){
        for (int i = 0; i < BUFFER_SIZE; i++){
            circBuffers[roi][i] = 0.0;
        }
    }

    // reset all other variables to original values
    writeIndex = 0;
    sampleCount = 0;
    samplesSinceUpdate = 0;
    firstEstimate = false;
    trigDSP = false;

    latestResult = {0.0, 0.0, 0.0, -1, false};
}

std::vector<double> bandPassFilter(const std::vector<double>& signal, double fps){

    // create a copy of the signal
    std::vector<double> filtered = signal;

    for (int s = 0; s < 4; s++){

        double x1 = 0.0;    // x[n-1]
        double x2 = 0.0;    // x[n-2]
        double y1 = 0.0;    // y[n-1]
        double y2 = 0.0;    // y[n-2]

        // iterate through each value in the sample
        for (int i = 0; i < filtered.size(); i++){

            // current sample
            double x = filtered[i];

            // current output
            // see top of file to see equation and coefficient implementation
            double y = SOS[s][0]*x + SOS[s][1]*x1 + SOS[s][2]*x2 - SOS[s][4]*y1 - SOS[s][5]*y2;

            // update the states
            x2 = x1;
            x1 = x;
            y2 = y1;
            y1 = y;

            filtered[i] = y;
        }
    }

    return filtered;
}

FinalResult getLatestResult(){
    return latestResult;
}