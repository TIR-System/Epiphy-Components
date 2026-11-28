#version 150

in vec3 Position;
in vec4 Color;
in vec2 UV0;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform vec4 BaseUvTransform;
uniform vec4 MaskUvTransform;

out vec4 vertexColor;
out vec2 texCoord0;
out vec2 maskCoord1;

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
    vertexColor = Color;
    texCoord0 = BaseUvTransform.xy + UV0 * BaseUvTransform.zw;
    maskCoord1 = MaskUvTransform.xy + UV0 * MaskUvTransform.zw;
}
