# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Stefan Gangefors
#
# R8 rules for the release build (ADR-0021), on top of
# proguard-android-optimize.txt and the libraries' own consumer rules
# (MapLibre, Compose, AndroidX bring theirs).
#
# UniFFI's Kotlin bindings call the Rust core through JNA, which finds
# classes, fields and methods by name at run time (Structure fields,
# Callback methods, native method binding), so R8 must neither rename nor
# remove any of them.

# JNA itself.
-keep class com.sun.jna.** { *; }

# Every class that extends or implements a JNA type: the bindings'
# Structures, Callbacks and Library interfaces, wherever they live.
-keep class * extends com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }

# The generated bindings (package set in core/moto-ffi/uniffi.toml).
-keep class se.gangefors.moto.core.** { *; }

# JNA reads Structure field order from a runtime annotation.
-keepattributes RuntimeVisibleAnnotations

# Reported missing by R8: JNA's desktop helpers (Native$AWT, reached only
# from Native.getComponentID and getWindowID for AWT windows) refer to
# java.awt, which Android lacks. The bindings never call them, so the
# references are never resolved at run time.
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
