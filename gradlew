#!/bin/sh
# Minimal Gradle wrapper launcher for LuxKeyboard.
# (The full stock gradlew can be regenerated any time with: gradle wrapper)
APP_HOME="$(cd "$(dirname "$0")" && pwd)"
exec java -classpath "$APP_HOME/gradle/wrapper/gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain "$@"
