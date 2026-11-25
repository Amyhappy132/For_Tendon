# Add project specific ProGuard rules here.
# For more details, see https://developer.android.com/build/shrink-code
-keepattributes *Annotation*
-keepclassmembers class * {
    @androidx.viewbinding.ViewBinding *;
}
