package xyz.cirno.pseudodcdimming.xposed;

import net.jcip.annotations.Immutable;

import xyz.cirno.pseudodcdimming.BacklightRequest;

@Immutable
public final class BacklightOverridePreferenceLocal {
    public final boolean enabled;
    public final float minimumOverrideBacklightLevel;
    public final float minimumOverrideBacklightNits;
    public final boolean duplicateApplicationWorkaround;
    final BacklightRequest floorRequest;
    public static final BacklightOverridePreferenceLocal DEFAULT = new BacklightOverridePreferenceLocal(false, 0.0f, 0.0f, false);

    public BacklightOverridePreferenceLocal(boolean enabled, float minimumOverrideBacklightLevel, float minimumOverrideBacklightNits, boolean duplicateApplicationWorkaround) {
        this.enabled = enabled;
        this.minimumOverrideBacklightLevel = minimumOverrideBacklightLevel;
        this.minimumOverrideBacklightNits = minimumOverrideBacklightNits;
        this.duplicateApplicationWorkaround = duplicateApplicationWorkaround;
        floorRequest = new BacklightRequest(minimumOverrideBacklightLevel, minimumOverrideBacklightNits,
                minimumOverrideBacklightLevel, minimumOverrideBacklightNits);
    }
}
