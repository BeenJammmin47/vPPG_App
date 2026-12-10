//
// Created by rando on 11/8/2026.
//

#ifndef ECE420_VPPG_VPPG_DSP_H
#define ECE420_VPPG_VPPG_DSP_H

#include <vector>

// BPM result that returns BPM and signa-to-noise ratio
struct BPMResult {
    double bpm;
    double snr;
};

// final result from confidence and bpm calculations
struct FinalResult {
    double bpm;
    double snr;
    double confidence;
    int selectedROI;
    bool valid;
};

// BPM calculation function
BPMResult calculateBPM(const std::vector<double>& signal,double fps);

// add new intensity samples to buffer
void addIntensitySamples(const std::vector<double>& intensities);

// reset intensity buffer
void resetIntensityBuffer();

// filtering function
std::vector<double> bandPassFilter(const std::vector<double>& signal, double fps);

// value getter
FinalResult getLatestResult();

#endif //ECE420_VPPG_VPPG_DSP_H
