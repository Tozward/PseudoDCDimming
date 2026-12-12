import io
import unittest

from tools.validate_os4_display import check_hardware_capture, check_optical_csv, check_restore_capture


def hardware_fixture():
    phases = []
    for level, alpha in ((0, None), (10, 25), (30, 77), (60, 153), (0, None)):
        lines = [f"=== {level}% ==="]
        for _ in range(2):
            lines.extend(("DBV: 435", "CRTC 203 ACTIVE=1",
                          "CRTC 203 SDE_DSPP_PCC_V4=12 size=144 data=" + "ab" * 144))
        lines.extend(("usesDeviceComposition=true", "usesClientComposition=false",
                      "colorTransformMatrix=[[1,0,0,0][0,1,0,0][0,0,1,0][0,0,0,1]]",
                      "mReadingModeEnabled=true", "mReadingModeType=2", "mForceDisableEyeCare=false"))
        if alpha is not None:
            lines.extend(("hwc: layer=0x4 composition=SOLID_COLOR (3)",
                          f"composition: SOLID_COLOR/SOLID_COLOR alpha: {alpha}"))
        phases.extend(lines)
    return "\n".join(phases) + "\n"


def optical_fixture(layer_white=10, layer_middle=0.04):
    lines = ["method,cycle,patch,dbv,x,y,z"]
    for cycle in range(3):
        for method in ("matrix", "layer"):
            for patch, luminance in (("white", 10 if method == "matrix" else layer_white),
                                     ("1", 0.02), ("2", 0.04 if method == "matrix" else layer_middle),
                                     ("3", 0.06)):
                lines.append(f"{method},{cycle},{patch},435,{luminance},{luminance},{luminance}")
    return io.StringIO("\n".join(lines))


class CaptureTests(unittest.TestCase):
    def test_complete_hardware_evidence(self):
        self.assertTrue(all(c.passed for c in check_hardware_capture(hardware_fixture(), 435)))

    def test_missing_and_changed_fields_fail(self):
        for old, new in (
            ("usesClientComposition=false", ""),
            ("usesClientComposition=false", "usesClientComposition=true"),
            ("DBV: 435", "DBV: 436"),
            ("mReadingModeEnabled=true", "mReadingModeEnabled=false"),
            ("CRTC 203 ACTIVE=1", "CRTC 203 ACTIVE=0"),
            ("ab" * 144, "ac" * 144),
            ("alpha: 153", "alpha: 155"),
            ("[[1,0,0,0]", "[[0.8,0,0,0]"),
        ):
            with self.subTest(old=old[:30], new=new[:30]):
                self.assertFalse(all(c.passed for c in check_hardware_capture(
                    hardware_fixture().replace(old, new, 1), 435)))

    def test_missing_stage_fails(self):
        self.assertFalse(all(c.passed for c in check_hardware_capture(
            hardware_fixture().split("=== 60% ===")[0], 435)))

    def test_auto_restore_allows_the_ramp_then_checks_settled_output(self):
        text = ("Baseline\nmode 1\nadjustment 0.18\nDBV 1058\n  mBrightnessReason=automatic\n"
                "During\nmode 1\nadjustment 0.18\nDBV 435\n  mBrightnessReason=temporary\n"
                "After\nmode 1\nadjustment 0.18\nDBV 730\n  mBrightnessReason=automatic\n")
        settled = "DBV 1058\nshade absent\n"
        self.assertTrue(all(c.passed for c in check_restore_capture(text, settled)))
        self.assertFalse(all(c.passed for c in check_restore_capture(text, "DBV 730\nshade absent")))
        self.assertFalse(all(c.passed for c in check_restore_capture(
            text.replace("adjustment 0.18", "adjustment 0.24", 1), settled)))

    def test_optics_requires_equal_white_and_preserved_dark_pairs(self):
        self.assertTrue(all(c.passed for c in check_optical_csv(optical_fixture(), 0.02)))
        self.assertFalse(all(c.passed for c in check_optical_csv(optical_fixture(layer_white=9.4), 0.02)))
        self.assertFalse(all(c.passed for c in check_optical_csv(optical_fixture(layer_middle=0.02), 0.02)))
        self.assertFalse(all(c.passed for c in check_optical_csv(io.StringIO(""), 0.02)))
