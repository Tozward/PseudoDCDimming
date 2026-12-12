// IBacklightOverrideStateListener.aidl
package xyz.cirno.pseudodcdimming;

parcelable BacklightRequest;

interface IBacklightOverrideStateListener {
    oneway void onBacklightUpdated(in BacklightRequest request, in BacklightRequest submitted,
            float gain, float matrixGain, boolean submissionComplete, boolean confirmedByProxy);
}
