package com.photodigitizer.app.capture

enum class CaptureState {
    CALIBRATE,
    EMPTY,
    SETTLING,
    CAPTURING,
    WAIT_FOR_CHANGE,
}

enum class CalibrationKind(val wireName: String, val label: String) {
    EMPTY_MAT("empty_mat", "Empty mat"),
    WHITE_SHEET("white_sheet", "White sheet"),
    GREY_CARD("grey_card", "Grey card (optional)"),
}
