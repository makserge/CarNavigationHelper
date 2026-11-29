package com.smsoft.carnavigationhelper.data.usb

// A plain (identity, one file) item for tests: the stored file has the installed name, in the item's folder
@Suppress("FunctionName")
fun UsbItem(kind: UsbKind, id: String, version: String, file: String, bytes: Long, sha256: String): UsbItem =
    UsbItem(kind, id, version, file, bytes, sha256, UsbStorage(UsbLimits.IDENTITY, bytes, sha256, listOf(UsbPart(file, bytes, sha256))))
