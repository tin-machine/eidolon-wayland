#version 300 es
layout(location=0) in vec2 position;
layout(location=1) in vec2 uv;
layout(location=2) in vec3 color;
uniform vec2 viewport;
uniform float offsetY;
out vec2 st;
out vec3 fg;
void main() {
    vec2 p = (position - vec2(0.,offsetY)) / viewport;
    gl_Position = vec4(p.x*2.-1., 1.-p.y*2., 0., 1.);
    st=uv; fg=color;
}
