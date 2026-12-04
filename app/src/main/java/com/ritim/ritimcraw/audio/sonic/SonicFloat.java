/* Sonic library
   Copyright 2010, 2011
   Bill Cox
   This file is part of the Sonic Library.

   This file is licensed under the Apache 2.0 license.
*/

/*
 * Adapted for Ritimcraw (WP 4.3, retimed audio cache) from the upstream Java
 * source vendored verbatim at third_party/sonic/Sonic.java (commit
 * b93885dcb70aae50c6f76b0fe4e0868f029a077e). Changes, all mechanical:
 *  - every sample buffer is a float[] (normalized -1..1) instead of short[],
 *    so the stretch never quantizes the mix's float audio to 16 bit; the AMDF
 *    pitch search and the overlap-add run in float;
 *  - only the time-stretch path is kept: pitch and rate are fixed at 1
 *    (setPitch / setRate accept 1 only), volume, chord pitch and the
 *    byte / short I/O helpers are removed;
 *  - the public stream API is writeFloat / readFloat / flush / setSpeed.
 * The algorithm (pitch-synchronous overlap-add, AMDF period search with the
 * 4 kHz down-sampled first pass, flush with appended silence) is unchanged.
 */

package com.ritim.ritimcraw.audio.sonic;

public final class SonicFloat {

    private static final int SONIC_MIN_PITCH = 65;
    private static final int SONIC_MAX_PITCH = 400;
    // This is used to down-sample some inputs to improve speed
    private static final int SONIC_AMDF_FREQ = 4000;

    private float[] inputBuffer;
    private float[] outputBuffer;
    private float[] downSampleBuffer;
    private float speed;
    private final int quality;
    private final int numChannels;
    private int inputBufferSize;
    private int outputBufferSize;
    private int numInputSamples;
    private int numOutputSamples;
    private int minPeriod;
    private int maxPeriod;
    private int maxRequired;
    private int remainingInputToCopy;
    private int sampleRate;
    private int prevPeriod;
    private float prevMinDiff;
    private float minDiff;
    private float maxDiff;

    /** Create a sonic stream of [numChannels] interleaved float channels at [sampleRate]. */
    public SonicFloat(int sampleRate, int numChannels) {
        if (sampleRate <= 0 || numChannels <= 0) throw new IllegalArgumentException("rate and channels must be > 0");
        this.numChannels = numChannels;
        this.quality = 0;
        allocateStreamBuffers(sampleRate);
        speed = 1.0f;
    }

    // Resize the array.
    private float[] resize(float[] oldArray, int newLength) {
        newLength *= numChannels;
        float[] newArray = new float[newLength];
        int length = Math.min(oldArray.length, newLength);
        System.arraycopy(oldArray, 0, newArray, 0, length);
        return newArray;
    }

    // Move samples from one array to another.  May move samples down within an array, but not up.
    private void move(float[] dest, int destPos, float[] source, int sourcePos, int numSamples) {
        System.arraycopy(source, sourcePos * numChannels, dest, destPos * numChannels, numSamples * numChannels);
    }

    public float getSpeed() {
        return speed;
    }

    /** Set the speed of the stream (2 = twice as fast, the pitch kept). */
    public void setSpeed(float speed) {
        if (!(speed > 0f)) throw new IllegalArgumentException("speed must be > 0");
        this.speed = speed;
    }

    /** Pitch is fixed at 1 in this adaptation (time-stretch only). */
    public void setPitch(float pitch) {
        if (pitch != 1.0f) throw new IllegalArgumentException("only pitch 1 is supported");
    }

    /** Rate is fixed at 1 in this adaptation (time-stretch only). */
    public void setRate(float rate) {
        if (rate != 1.0f) throw new IllegalArgumentException("only rate 1 is supported");
    }

    public int getNumChannels() {
        return numChannels;
    }

    // Allocate stream buffers.
    private void allocateStreamBuffers(int sampleRate) {
        minPeriod = sampleRate / SONIC_MAX_PITCH;
        maxPeriod = sampleRate / SONIC_MIN_PITCH;
        maxRequired = 2 * maxPeriod;
        inputBufferSize = maxRequired;
        inputBuffer = new float[maxRequired * numChannels];
        outputBufferSize = maxRequired;
        outputBuffer = new float[maxRequired * numChannels];
        downSampleBuffer = new float[maxRequired];
        this.sampleRate = sampleRate;
        prevPeriod = 0;
    }

    // Enlarge the output buffer if needed.
    private void enlargeOutputBufferIfNeeded(int numSamples) {
        if (numOutputSamples + numSamples > outputBufferSize) {
            outputBufferSize += (outputBufferSize >> 1) + numSamples;
            outputBuffer = resize(outputBuffer, outputBufferSize);
        }
    }

    // Enlarge the input buffer if needed.
    private void enlargeInputBufferIfNeeded(int numSamples) {
        if (numInputSamples + numSamples > inputBufferSize) {
            inputBufferSize += (inputBufferSize >> 1) + numSamples;
            inputBuffer = resize(inputBuffer, inputBufferSize);
        }
    }

    // Add the input samples to the input buffer.
    private void addFloatSamplesToInputBuffer(float[] samples, int offset, int numSamples) {
        if (numSamples == 0) {
            return;
        }
        enlargeInputBufferIfNeeded(numSamples);
        System.arraycopy(samples, offset, inputBuffer, numInputSamples * numChannels, numSamples * numChannels);
        numInputSamples += numSamples;
    }

    // Remove input samples that we have already processed.
    private void removeInputSamples(int position) {
        int remainingSamples = numInputSamples - position;
        move(inputBuffer, 0, inputBuffer, position, remainingSamples);
        numInputSamples = remainingSamples;
    }

    // Just copy from the array to the output buffer
    private void copyToOutput(float[] samples, int position, int numSamples) {
        enlargeOutputBufferIfNeeded(numSamples);
        move(outputBuffer, numOutputSamples, samples, position, numSamples);
        numOutputSamples += numSamples;
    }

    // Just copy from the input buffer to the output buffer.  Return num samples copied.
    private int copyInputToOutput(int position) {
        int numSamples = remainingInputToCopy;
        if (numSamples > maxRequired) {
            numSamples = maxRequired;
        }
        copyToOutput(inputBuffer, position, numSamples);
        remainingInputToCopy -= numSamples;
        return numSamples;
    }

    /**
     * Read up to [maxSamples] frames of output into [samples] from [offset]
     * (interleaved). Returns the frames read; 0 is not an error.
     */
    public int readFloat(float[] samples, int offset, int maxSamples) {
        int numSamples = numOutputSamples;
        int remainingSamples = 0;
        if (numSamples == 0) {
            return 0;
        }
        if (numSamples > maxSamples) {
            remainingSamples = numSamples - maxSamples;
            numSamples = maxSamples;
        }
        System.arraycopy(outputBuffer, 0, samples, offset, numSamples * numChannels);
        move(outputBuffer, 0, outputBuffer, numSamples, remainingSamples);
        numOutputSamples = remainingSamples;
        return numSamples;
    }

    /**
     * Force the stream to generate output using whatever data it currently
     * has.  No extra delay is added to the output, but flushing in the middle of
     * words could introduce distortion.
     */
    public void flush() {
        int remainingSamples = numInputSamples;
        float s = speed;
        int expectedOutputSamples = numOutputSamples + (int) (remainingSamples / s + 0.5f);

        // Add enough silence to flush the input buffer.
        enlargeInputBufferIfNeeded(remainingSamples + 2 * maxRequired);
        java.util.Arrays.fill(inputBuffer, remainingSamples * numChannels,
                (remainingSamples + 2 * maxRequired) * numChannels, 0f);
        numInputSamples += 2 * maxRequired;
        processStreamInput();
        // Throw away any extra samples we generated due to the silence we added.
        if (numOutputSamples > expectedOutputSamples) {
            numOutputSamples = expectedOutputSamples;
        }
        // Empty the input buffer.
        numInputSamples = 0;
        remainingInputToCopy = 0;
    }

    /** Return the number of frames in the output buffer. */
    public int samplesAvailable() {
        return numOutputSamples;
    }

    // If skip is greater than one, average skip samples together and write them to
    // the down-sample buffer.  If numChannels is greater than one, mix the channels
    // together as we down sample.
    private void downSampleInput(float[] samples, int position, int skip) {
        int numSamples = maxRequired / skip;
        int samplesPerValue = numChannels * skip;
        float value;

        position *= numChannels;
        for (int i = 0; i < numSamples; i++) {
            value = 0f;
            for (int j = 0; j < samplesPerValue; j++) {
                value += samples[position + i * samplesPerValue + j];
            }
            value /= samplesPerValue;
            downSampleBuffer[i] = value;
        }
    }

    // Find the best frequency match in the range, and given a sample skip multiple.
    // For now, just find the pitch of the first channel.
    private int findPitchPeriodInRange(float[] samples, int position, int minPeriod, int maxPeriod, int stride) {
        int bestPeriod = 0, worstPeriod = 255;
        float minDiff = 1f, maxDiff = 0f;

        position *= stride;
        for (int period = minPeriod; period <= maxPeriod; period++) {
            float diff = 0f;
            for (int i = 0; i < period; i++) {
                float sVal = samples[position + i * stride];
                float pVal = samples[position + (period + i) * stride];
                diff += sVal >= pVal ? sVal - pVal : pVal - sVal;
            }
            if (diff * bestPeriod < minDiff * period) {
                minDiff = diff;
                bestPeriod = period;
            }
            if (diff * worstPeriod > maxDiff * period) {
                maxDiff = diff;
                worstPeriod = period;
            }
        }
        if (bestPeriod == 0) bestPeriod = minPeriod; // all-silent window: any period is as good
        this.minDiff = minDiff / bestPeriod;
        this.maxDiff = maxDiff / worstPeriod;

        return bestPeriod;
    }

    // At abrupt ends of voiced words, we can have pitch periods that are better
    // approximated by the previous pitch period estimate.  Try to detect this case.
    private boolean prevPeriodBetter(float minDiff, float maxDiff, boolean preferNewPeriod) {
        if (minDiff == 0f || prevPeriod == 0) {
            return false;
        }
        if (preferNewPeriod) {
            if (maxDiff > minDiff * 3) {
                // Got a reasonable match this period
                return false;
            }
            if (minDiff * 2 <= prevMinDiff * 3) {
                // Mismatch is not that much greater this period
                return false;
            }
        } else {
            if (minDiff <= prevMinDiff) {
                return false;
            }
        }
        return true;
    }

    // Find the pitch period.  This is a critical step, and we may have to try
    // multiple ways to get a good answer.  This version uses AMDF.  To improve
    // speed, we down sample by an integer factor get in the 11KHz range, and then
    // do it again with a narrower frequency range without down sampling
    private int findPitchPeriod(float[] samples, int position, boolean preferNewPeriod) {
        int period, retPeriod;
        int skip = 1;

        if (sampleRate > SONIC_AMDF_FREQ && quality == 0) {
            skip = sampleRate / SONIC_AMDF_FREQ;
        }
        if (numChannels == 1 && skip == 1) {
            period = findPitchPeriodInRange(samples, position, minPeriod, maxPeriod, 1);
        } else {
            downSampleInput(samples, position, skip);
            period = findPitchPeriodInRange(downSampleBuffer, 0, minPeriod / skip, maxPeriod / skip, 1);
            if (skip != 1) {
                period *= skip;
                int minP = period - (skip << 2);
                int maxP = period + (skip << 2);
                if (minP < minPeriod) {
                    minP = minPeriod;
                }
                if (maxP > maxPeriod) {
                    maxP = maxPeriod;
                }
                if (numChannels == 1) {
                    period = findPitchPeriodInRange(samples, position, minP, maxP, 1);
                } else {
                    downSampleInput(samples, position, 1);
                    period = findPitchPeriodInRange(downSampleBuffer, 0, minP, maxP, 1);
                }
            }
        }
        if (prevPeriodBetter(minDiff, maxDiff, preferNewPeriod)) {
            retPeriod = prevPeriod;
        } else {
            retPeriod = period;
        }
        prevMinDiff = minDiff;
        prevPeriod = period;
        return retPeriod;
    }

    // Overlap two sound segments, ramp the volume of one down, while ramping the
    // other one from zero up, and add them, storing the result at the output.
    private void overlapAdd(int numSamples, int numChannels, float[] out, int outPos,
                            float[] rampDown, int rampDownPos, float[] rampUp, int rampUpPos) {
        for (int i = 0; i < numChannels; i++) {
            int o = outPos * numChannels + i;
            int u = rampUpPos * numChannels + i;
            int d = rampDownPos * numChannels + i;
            for (int t = 0; t < numSamples; t++) {
                out[o] = (rampDown[d] * (numSamples - t) + rampUp[u] * t) / numSamples;
                o += numChannels;
                d += numChannels;
                u += numChannels;
            }
        }
    }

    // Skip over a pitch period, and copy period/speed samples to the output
    private int skipPitchPeriod(float[] samples, int position, float speed, int period) {
        int newSamples;

        if (speed >= 2.0f) {
            newSamples = (int) (period / (speed - 1.0f));
        } else {
            newSamples = period;
            remainingInputToCopy = (int) (period * (2.0f - speed) / (speed - 1.0f));
        }
        enlargeOutputBufferIfNeeded(newSamples);
        overlapAdd(newSamples, numChannels, outputBuffer, numOutputSamples, samples, position,
                samples, position + period);
        numOutputSamples += newSamples;
        return newSamples;
    }

    // Insert a pitch period, and determine how much input to copy directly.
    private int insertPitchPeriod(float[] samples, int position, float speed, int period) {
        int newSamples;

        if (speed < 0.5f) {
            newSamples = (int) (period * speed / (1.0f - speed));
        } else {
            newSamples = period;
            remainingInputToCopy = (int) (period * (2.0f * speed - 1.0f) / (1.0f - speed));
        }
        enlargeOutputBufferIfNeeded(period + newSamples);
        move(outputBuffer, numOutputSamples, samples, position, period);
        overlapAdd(newSamples, numChannels, outputBuffer, numOutputSamples + period, samples,
                position + period, samples, position);
        numOutputSamples += period + newSamples;
        return newSamples;
    }

    // Resample as many pitch periods as we have buffered on the input.
    private void changeSpeed(float speed) {
        int numSamples = numInputSamples;
        int position = 0, period, newSamples;

        if (numInputSamples < maxRequired) {
            return;
        }
        do {
            if (remainingInputToCopy > 0) {
                newSamples = copyInputToOutput(position);
                position += newSamples;
            } else {
                period = findPitchPeriod(inputBuffer, position, true);
                if (speed > 1.0) {
                    newSamples = skipPitchPeriod(inputBuffer, position, speed, period);
                    position += period + newSamples;
                } else {
                    newSamples = insertPitchPeriod(inputBuffer, position, speed, period);
                    position += newSamples;
                }
            }
        } while (position + maxRequired <= numSamples);
        removeInputSamples(position);
    }

    // Resample as many pitch periods as we have buffered on the input.
    private void processStreamInput() {
        float s = speed;
        if (s > 1.00001 || s < 0.99999) {
            changeSpeed(s);
        } else {
            copyToOutput(inputBuffer, 0, numInputSamples);
            numInputSamples = 0;
        }
    }

    /** Write [numSamples] interleaved frames of [samples] from [offset] to the stream and process them. */
    public void writeFloat(float[] samples, int offset, int numSamples) {
        addFloatSamplesToInputBuffer(samples, offset, numSamples);
        processStreamInput();
    }
}
