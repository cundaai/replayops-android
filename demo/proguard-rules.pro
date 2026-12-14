# The SDK's public surface is called by name from host apps.
-keep class ai.replayops.sdk.ReplayOps { *; }
# Keep line numbers, and keep the original file name available, so a retraced
# stack can report where in the source it happened.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
