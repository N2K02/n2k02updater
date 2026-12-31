# Error Prone's CLASS-retained IncompatibleModifiers annotation has a deprecated
# value() parameter typed as this JDK compiler model enum. Android does not provide
# it, and the enum is not used by runtime test logic.
# See google/error-prone annotations IncompatibleModifiers.java (v2.36.0):
# https://github.com/google/error-prone/blob/v2.36.0/annotations/src/main/java/com/google/errorprone/annotations/IncompatibleModifiers.java
# Scope this single diagnostic to the instrumentation APK only through testProguardFiles.
# Do not suppress any other missing classes or alter shipped host/library R8 rules.
-dontwarn javax.lang.model.element.Modifier
