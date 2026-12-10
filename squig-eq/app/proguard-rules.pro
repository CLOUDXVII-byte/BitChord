# kotlinx.serialization keeps generated serializers via the plugin; nothing else is
# reflected on. The release build is not minified, so this file only documents intent.
-keepattributes *Annotation*, InnerClasses
-dontwarn kotlinx.serialization.**
