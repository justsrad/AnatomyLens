package com.example.anatomylens.render

import android.opengl.GLES30

/** Compiles and links a GLES 3 program; throws with the driver's log if either step fails. */
internal fun linkProgram(vertex: String, fragment: String): Int {
    fun compile(type: Int, src: String): Int {
        val id = GLES30.glCreateShader(type)
        GLES30.glShaderSource(id, src)
        GLES30.glCompileShader(id)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "Shader compile failed: " + GLES30.glGetShaderInfoLog(id) }
        return id
    }
    val p = GLES30.glCreateProgram()
    GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vertex))
    GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fragment))
    GLES30.glLinkProgram(p)
    val ok = IntArray(1)
    GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
    check(ok[0] != 0) { "Program link failed: " + GLES30.glGetProgramInfoLog(p) }
    return p
}
