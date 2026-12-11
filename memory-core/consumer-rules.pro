# Room 生成类与实体保持可反射访问
-keep class io.yuanbao.memory.longterm.room.** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-dontwarn androidx.room.**
# AppSearch 文档构建器在部分版本通过反射解析属性
-keep class androidx.appsearch.app.GenericDocument$Builder { *; }
-dontwarn androidx.appsearch.**
