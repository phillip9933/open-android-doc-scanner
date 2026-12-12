# Preserve the name-based bindings and callback used by the bundled JNI libraries.
-keepclasseswithmembernames,includedescriptorclasses class com.googlecode.tesseract.android.** {
    native <methods>;
}
-keepclasseswithmembernames,includedescriptorclasses class com.googlecode.leptonica.android.** {
    native <methods>;
}
-keepclassmembers class com.googlecode.tesseract.android.TessBaseAPI {
    protected void onProgressValues(int,int,int,int,int,int,int,int,int);
}
