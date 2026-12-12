package me.magnum.melonds.legend;

import android.graphics.Rect;

import com.dsemu.drastic.DraSticJNI;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.function.BooleanSupplier;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

import static android.opengl.GLES20.*;

/** Presents the two completed DS screens through DraStic's native texture uploader. */
final class DraSticVideo implements android.opengl.GLSurfaceView.Renderer {
    private static final int WIDTH = 256;
    private static final int HEIGHT = 192;
    private static final String VERTEX =
            "attribute vec2 position; attribute vec2 uv; varying vec2 pixel;"
            + "void main() { gl_Position = vec4(position, 0., 1.); pixel = uv; }";
    private static final String FRAGMENT =
            "precision mediump float; varying vec2 pixel; uniform sampler2D screen;"
            + "void main() { gl_FragColor = vec4(texture2D(screen, pixel).rgb, 1.); }";

    private final Object coreLock;
    private final BooleanSupplier running;
    private final int[] textures = new int[2];
    private final float[] coordinates = new float[12 * 4];
    private final FloatBuffer vertices = ByteBuffer.allocateDirect(coordinates.length * Float.BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private volatile Rect[] screens;
    private Rect[] drawnScreens;
    private int surfaceWidth;
    private int surfaceHeight;
    private int program;

    DraSticVideo(Object coreLock, BooleanSupplier running) {
        this.coreLock = coreLock;
        this.running = running;
    }

    void setScreens(Rect top, Rect bottom) {
        screens = new Rect[]{new Rect(top), new Rect(bottom)};
    }

    @Override public void onSurfaceCreated(GL10 ignored, EGLConfig config) {
        program = glCreateProgram();
        int vertex = shader(GL_VERTEX_SHADER, VERTEX);
        int fragment = shader(GL_FRAGMENT_SHADER, FRAGMENT);
        glAttachShader(program, vertex);
        glAttachShader(program, fragment);
        glBindAttribLocation(program, 0, "position");
        glBindAttribLocation(program, 1, "uv");
        glLinkProgram(program);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        glUseProgram(program);
        glUniform1i(glGetUniformLocation(program, "screen"), 0);
        glActiveTexture(GL_TEXTURE0);
        glGenTextures(textures.length, textures, 0);
        for (int id : textures) {
            glBindTexture(GL_TEXTURE_2D, id);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, WIDTH, HEIGHT, 0, GL_RGBA, GL_UNSIGNED_BYTE, null);
        }
        glClearColor(0, 0, 0, 1);
        drawnScreens = null;
    }

    @Override public void onSurfaceChanged(GL10 ignored, int width, int height) {
        surfaceWidth = width;
        surfaceHeight = height;
        drawnScreens = null;
        glViewport(0, 0, width, height);
    }

    @Override public void onDrawFrame(GL10 ignored) {
        glClear(GL_COLOR_BUFFER_BIT);
        Rect[] current = screens;
        if (current == null || surfaceWidth == 0 || surfaceHeight == 0) return;
        if (drawnScreens != current) {
            quad(0, current[0]);
            quad(6, current[1]);
            vertices.position(0);
            vertices.put(coordinates);
            drawnScreens = current;
        }
        glUseProgram(program);
        glEnableVertexAttribArray(0);
        glEnableVertexAttribArray(1);
        vertices.position(0);
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 4 * Float.BYTES, vertices);
        vertices.position(2);
        glVertexAttribPointer(1, 2, GL_FLOAT, false, 4 * Float.BYTES, vertices);
        synchronized (coreLock) {
            if (running.getAsBoolean()) DraSticJNI.renderFrame(textures[0], textures[1], false);
        }
    }

    private void quad(int first, Rect screen) {
        float left = 2f * screen.left / surfaceWidth - 1;
        float right = 2f * screen.right / surfaceWidth - 1;
        float top = 1 - 2f * screen.top / surfaceHeight;
        float bottom = 1 - 2f * screen.bottom / surfaceHeight;
        vertex(first, left, top, 0, 0);
        vertex(first + 1, right, top, 1, 0);
        vertex(first + 2, left, bottom, 0, 1);
        vertex(first + 3, right, top, 1, 0);
        vertex(first + 4, right, bottom, 1, 1);
        vertex(first + 5, left, bottom, 0, 1);
    }

    private void vertex(int index, float x, float y, float u, float v) {
        int offset = index * 4;
        coordinates[offset] = x;
        coordinates[offset + 1] = y;
        coordinates[offset + 2] = u;
        coordinates[offset + 3] = v;
    }

    private static int shader(int type, String source) {
        int id = glCreateShader(type);
        glShaderSource(id, source);
        glCompileShader(id);
        return id;
    }
}
