package xyz.cirno.pseudodcdimming;

import android.os.BadParcelableException;
import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;

import net.jcip.annotations.Immutable;

@Immutable
public final class BacklightRequest implements Parcelable {
    private static final int PARCEL_SIZE = Integer.BYTES + 4 * Float.BYTES;
    public final float sdrBacklightLevel;
    public final float sdrBacklightNits;
    public final float backlightLevel;
    public final float backlightNits;

    public BacklightRequest(float sdrBacklightLevel, float sdrBacklightNits, float backlightLevel, float backlightNits) {
        this.sdrBacklightLevel = sdrBacklightLevel;
        this.sdrBacklightNits = sdrBacklightNits;
        this.backlightLevel = backlightLevel;
        this.backlightNits = backlightNits;
    }

    public boolean matches(float sdrLevel, float sdrNits, float level, float nits) {
        return Float.compare(sdrBacklightLevel, sdrLevel) == 0
                && Float.compare(sdrBacklightNits, sdrNits) == 0
                && Float.compare(backlightLevel, level) == 0
                && Float.compare(backlightNits, nits) == 0;
    }

    public static final BacklightRequest INVALID = new BacklightRequest(Float.NaN, Float.NaN, Float.NaN, Float.NaN);

    public static final Creator<BacklightRequest> CREATOR = new Creator<>() {
        @Override
        public BacklightRequest createFromParcel(Parcel in) {
            int available = in.dataAvail();
            if (available < Integer.BYTES) {
                throw new BadParcelableException("Missing backlight request size");
            }
            int start = in.dataPosition();
            int size = in.readInt();
            if (size < Integer.BYTES || size > available) {
                throw new BadParcelableException("Invalid backlight request size");
            }
            int end = start + size;
            try {
                if (size < PARCEL_SIZE) return INVALID;
                float level = in.readFloat();
                float nits = in.readFloat();
                float sdrLevel = in.readFloat();
                float sdrNits = in.readFloat();
                return new BacklightRequest(sdrLevel, sdrNits, level, nits);
            } finally {
                in.setDataPosition(end);
            }
        }

        @Override
        public BacklightRequest[] newArray(int size) {
            return new BacklightRequest[size];
        }
    };

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        final var pos0 = dest.dataPosition();
        dest.writeInt(0);
        dest.writeFloat(backlightLevel);
        dest.writeFloat(backlightNits);
        dest.writeFloat(sdrBacklightLevel);
        dest.writeFloat(sdrBacklightNits);
        final var pos1 = dest.dataPosition();
        dest.setDataPosition(pos0);
        dest.writeInt(pos1 - pos0);
        dest.setDataPosition(pos1);
    }
}
