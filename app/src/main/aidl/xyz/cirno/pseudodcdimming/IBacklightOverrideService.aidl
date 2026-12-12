// IBacklightOverrideService.aidl
package xyz.cirno.pseudodcdimming;

import xyz.cirno.pseudodcdimming.IBacklightOverrideStateListener;
import xyz.cirno.pseudodcdimming.BacklightOverridePreference;
import xyz.cirno.pseudodcdimming.CalibrationReading;

interface IBacklightOverrideService {
    const int VERSION = 5;
    BacklightOverridePreference getPreference();
    void putPreference(in BacklightOverridePreference pref);

    void registerBacklightOverrideStateListener(IBacklightOverrideStateListener listener);
    void removeBacklightOverrideStateListener(IBacklightOverrideStateListener listener);
    CalibrationReading getCalibrationReading();
    boolean startCalibration(IBinder owner, float targetHal);
    void stopCalibration(IBinder owner);
    boolean updateCalibration(IBinder owner, float targetHal);
    boolean renewCalibration(IBinder owner);
}
