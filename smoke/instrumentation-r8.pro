# Android instantiates this test-only platform runner by manifest class name.
# Preserve its entry points; host and library R8 configuration stays unchanged.
-keep class dev.n2k02.updater.smoke.ArneUpdaterSmokeInstrumentation { *; }
