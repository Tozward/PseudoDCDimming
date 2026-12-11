package xyz.cirno.pseudodcdimming;

parcelable CalibrationReading {
    float halBrightness;
    float nits;
    int driverLevel = -1;
    int driverMaximum = -1;
    boolean available;
    long requestSequence = -1;
}
