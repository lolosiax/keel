package moe.lolosia.keel.api.http

import kotlinx.coroutines.flow.Flow
import moe.lolosia.keel.classpath.ClasspathResource

/** [formData] 的构建器。 */
class FormDataBuilder {

    private val fields = mutableListOf<FormData.Field>()
    private val files = mutableListOf<FormData.File>()

    /** 追加一个文本字段；重复调用同名会展开成多个 part。 */
    fun field(name: String, value: String) {
        fields += FormData.Field(name, listOf(value))
    }

    /** 追加同名多值字段。 */
    fun field(name: String, values: List<String>) {
        if (values.isEmpty()) return
        fields += FormData.Field(name, values)
    }

    /** 追加一个流式文件 part。 */
    fun file(
        name: String,
        fileName: String,
        chunks: Flow<ByteArray>,
        contentType: String = DEFAULT_CONTENT_TYPE,
        size: Long = -1,
    ) {
        files += FormData.File(name, fileName, contentType, chunks, size)
    }

    /** 追加一个来自 classpath / `.keel` 包内资源的文件 part；大小取自资源句柄。 */
    fun file(
        name: String,
        fileName: String,
        resource: ClasspathResource,
        contentType: String = DEFAULT_CONTENT_TYPE,
        bufferSize: Int = DEFAULT_BUFFER_SIZE,
    ) {
        files += FormData.File(name, fileName, contentType, resource.asChunks(bufferSize), resource.size)
    }

    fun build(): FormData = FormData(fields.toList(), files.toList())
}

/** 构造 multipart 表单。 */
fun formData(block: FormDataBuilder.() -> Unit): FormData =
    FormDataBuilder().apply(block).build()
