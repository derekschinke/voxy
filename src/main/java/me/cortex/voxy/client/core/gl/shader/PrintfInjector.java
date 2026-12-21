package me.cortex.voxy.client.core.gl.shader;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.util.AbstractDownloadStream;
import me.cortex.voxy.client.core.rendering.util.ShaderPrintf;

import java.util.function.Consumer;

import static org.lwjgl.opengl.ARBDirectStateAccess.nglClearNamedBufferData;
import static org.lwjgl.opengl.GL11.GL_UNSIGNED_INT;
import static org.lwjgl.opengl.GL30.GL_R32UI;
import static org.lwjgl.opengl.GL30.glBindBufferBase;
import static org.lwjgl.opengl.GL30C.GL_RED_INTEGER;
import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL45.nglClearNamedBufferSubData;

public class PrintfInjector implements IShaderProcessor {
    private final GlBuffer textBuffer;
    private final int bindingIndex;
    private final ShaderPrintf formatter;

    public PrintfInjector(int bufferSize, int bufferBindingIndex, Consumer<String> callback) {
        this(bufferSize, bufferBindingIndex, callback, null);
    }

    public PrintfInjector(int bufferSize, int bufferBindingIndex, Consumer<String> callback, Runnable pre) {
        this.textBuffer = new GlBuffer(bufferSize*4L+4);
        nglClearNamedBufferData(this.textBuffer.id, GL_R32UI, GL_RED_INTEGER, GL_UNSIGNED_INT, 0);
        this.bindingIndex = bufferBindingIndex;
        this.formatter = new ShaderPrintf(bufferBindingIndex, callback, pre);
    }

    public String transformInject(String src) {
        return formatter.transformInject(src);
    }

    public void bind() {
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, this.bindingIndex, this.textBuffer.id);
    }

    public void download() {
        AbstractDownloadStream.INSTANCE().download(this.textBuffer, formatter::processResult);
        nglClearNamedBufferSubData(this.textBuffer.id, GL_R32UI, 0, 4, GL_RED_INTEGER, GL_UNSIGNED_INT, 0);
    }

    public void free() {
        this.textBuffer.free();
    }

    @Override
    public String process(ShaderType type, String source) {
        return this.transformInject(source);
    }
}
