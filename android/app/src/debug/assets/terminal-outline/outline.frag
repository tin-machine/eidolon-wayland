#version 300 es
precision highp float;
uniform sampler2D coverage;
uniform sampler2D mtsdf;
uniform sampler2D border;
uniform int mode, backend;
uniform float width;
uniform vec4 foreground, outline;
in vec2 st;
in vec3 fg;
out vec4 pixel;
float median3(vec3 v) { return max(min(v.x,v.y), min(max(v.x,v.y),v.z)); }
vec3 linear(vec3 s) { return mix(pow((s+.055)/1.055,vec3(2.4)), s/12.92, lessThanEqual(s,vec3(.04045))); }
vec3 srgb(vec3 l) { return mix(1.055*pow(l,vec3(1./2.4))-.055, 12.92*l, lessThanEqual(l,vec3(.0031308))); }
void main() {
    vec4 m = backend==3 ? texture(border,st) : texture(coverage,st);
    float a = m.r;
    float f = width < 1.5 ? m.g : m.b;
    if (backend == 1 || backend == 2) {
        vec4 d=texture(mtsdf,st);
        vec2 texels=st*vec2(textureSize(mtsdf,0));
        float footprint=max(.001,max(length(dFdx(texels)),length(dFdy(texels))));
        float outer=backend==1 ? d.a : median3(d.rgb);
        a=clamp((outer-.5)*8./footprint+.5,0.,1.);
        f=clamp(((d.a-.5)*8.-width)/footprint+.5,0.,a);
    }
    if (backend==4 && mode!=0) {
        vec2 stepUV=1./vec2(textureSize(coverage,0));
        f=a;
        for (int y=-2; y<=2; ++y) for (int x=-2; x<=2; ++x) {
            if (float(x*x+y*y)<=width*width)
                f=min(f,texture(coverage,st+vec2(x,y)*stepUV).r);
        }
    }
    if (mode==0 || width==0.) f=a;
    else if (mode==2) f=max(f,m.a*a);
    if (a<=0.) { pixel=vec4(0.); return; }
    vec3 textColor = foreground.a>0. ? foreground.rgb : fg;
    if (f>=a || (outline.a>0. && all(equal(outline.rgb,textColor)))) {
        pixel=vec4(textColor*a,a);
        return;
    }
    vec3 fill=linear(textColor);
    vec3 edge=vec3(dot(fill,vec3(.2126,.7152,.0722))>.3 ? 0. : 1.);
    edge=mix(edge,linear(outline.rgb),outline.a);
    pixel=vec4(a*srgb(fill+(edge-fill)*((a-f)/a)),a);
}
