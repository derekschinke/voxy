
//All the screenspace computuation code, hiz culling + size/screenspace AABB size computation
// to determin whether child node should be visited
// it controls the actions of the traversal logic
//NOTEEE!!! SO can do a few things, technically since atm its split not useing persistent threads
// can use mesh shaders to do rasterized occlution directly with a meshdrawindirect, one per layer
//Persistent threads might still be viable/usable since the inital lods supplied to the culler are mixed level
// (basiclly the minimum guarenteed value, like dont supply a top level lod right in front of the camera, since that is guarenteed not to, never be that level)
// do this based on camera distance computation

//changing the base level/root of the graph for some nodes can be really tricky and incorrect so might not be worth it but it should help
// substantually for performance (for both persistent threads and incremental)


#import <voxy:util/depthutils.glsl>
#import <voxy:lod/fluid.glsl>

layout(binding = HIZ_BINDING) uniform sampler2D hizDepthSampler;

//TODO: maybe do spher bounds aswell? cause they have different accuracies but are both over estimates (liberals (non conservative xD))
// so can do &&

bool within(vec2 a, vec2 b, vec2 c) {
    return all(lessThan(a,b)) && all(lessThan(b, c));
}

bool within(vec3 a, vec3 b, vec3 c) {
    return all(lessThan(a,b)) && all(lessThan(b, c));
}

bool within(float a, float b, float c) {
    return a<b && b<c;
}

float crossMag(vec2 a, vec2 b) {
    return abs(a.x*b.y-b.x*a.y);
}

bool checkPointInView(vec4 point) {
    return within(vec3(-point.w,-point.w,0.0f), point.xyz, vec3(point.w));
}

vec3 _minBB = vec3(0.0f);
vec3 _maxBB = vec3(0.0f);
bool _frustumCulled = false;
//The box reaches behind the camera, so _minBB and _maxBB do not bound it on the screen
bool _reachesBehindCamera = false;

float _screenSize = 0.0f;

#ifdef VOXY_VULKAN
#define VOXY_JITTER_FRUSTUM
#import <voxy:lod/vulkan/view_jitter.glsl>
#elif defined(TAA)
vec2 getTAA();
#endif

UnpackedNode node22;
//Sets up screenspace with the given node id, returns true on success false on failure/should not continue
//Accesses data that is setup in the main traversal and is just shared to here
void setupScreenspace(in UnpackedNode node) {
    //TODO: Need to do aabb size for the nodes, it must be an overesimate of all the children

    node22 = node;
    /*
    Transform transform = transforms[getTransformIndex(node)];

    vec3 point = VP*(((transform.transform*vec4((node.pos<<node.lodLevel) - transform.originPos.xyz, 1))
                    + (transform.worldPos.xyz-camChunkPos))-camSubChunk);
                    */


    vec3 basePos = vec3(((node.pos<<node.lodLevel)-camSecPos)<<5)-camSubSecPos;

    //Both culling tests use the node's cube grown by this much on every side. A fluid quad at
    // the edge of a section is drawn that far past the cube (lod/quad_util.glsl), and it must not
    // go missing with the node. Every node is grown, because a node does not say whether it or a
    // node below it holds a fluid. The cells of those below are smaller, so this growth covers them.
    float growth = FLUID_EDGE_EPSILON*float(1<<node.lodLevel);
    vec3 grownPos = basePos-growth;
    float grownSize = float(32<<node.lodLevel)+2.0f*growth;

    #ifdef VOXY_VULKAN
    _frustumCulled = outsideFrustum(vxShiftFrustum(frustum, MVP), grownPos, grownSize);
    #else
    _frustumCulled = outsideFrustum(frustum, grownPos, grownSize);
    #endif

    //Fast exit
    if (_frustumCulled) {
        return;
    }

    //TODO: CHECK THIS IS AT ALL RIGHT
    vec4 P000 = MVP * vec4(basePos, 1);
    mat3x4 Axis = mat3x4(MVP)*float(32<<node.lodLevel);
    vec4 P100 = Axis[0] + P000;
    vec4 P001 = Axis[2] + P000;
    vec4 P101 = Axis[2] + P100;
    vec4 P010 = Axis[1] + P000;
    vec4 P110 = Axis[1] + P100;
    vec4 P011 = Axis[1] + P001;
    vec4 P111 = Axis[1] + P101;

    //vec4 P000 = MVP * vec4(basePos, 1);
    //vec4 P100 = MVP * vec4(basePos+vec3(1,0,0)*(32<<node.lodLevel), 1);
    //vec4 P001 = MVP * vec4(basePos+vec3(0,0,1)*(32<<node.lodLevel), 1);
    //vec4 P101 = MVP * vec4(basePos+vec3(1,0,1)*(32<<node.lodLevel), 1);
    //vec4 P010 = MVP * vec4(basePos+vec3(0,1,0)*(32<<node.lodLevel), 1);
    //vec4 P110 = MVP * vec4(basePos+vec3(1,1,0)*(32<<node.lodLevel), 1);
    //vec4 P011 = MVP * vec4(basePos+vec3(0,1,1)*(32<<node.lodLevel), 1);
    //vec4 P111 = MVP * vec4(basePos+vec3(1,1,1)*(32<<node.lodLevel), 1);


    //Perspective divide + convert to screenspace (i.e. range 0->1 if within viewport)
    vec3 p000 = NDC2SCREEN(P000.xyz/P000.w);
    vec3 p100 = NDC2SCREEN(P100.xyz/P100.w);
    vec3 p001 = NDC2SCREEN(P001.xyz/P001.w);
    vec3 p101 = NDC2SCREEN(P101.xyz/P101.w);
    vec3 p010 = NDC2SCREEN(P010.xyz/P010.w);
    vec3 p110 = NDC2SCREEN(P110.xyz/P110.w);
    vec3 p011 = NDC2SCREEN(P011.xyz/P011.w);
    vec3 p111 = NDC2SCREEN(P111.xyz/P111.w);


    {//Compute exact screenspace size, of the cube that is not grown: it selects the level of detail
        float ssize = 0;
        {//Faces from 0,0,0

            vec2 A = p100.xy-p000.xy;
            vec2 B = p010.xy-p000.xy;
            vec2 C = p001.xy-p000.xy;
            ssize += crossMag(A,B);
            ssize += crossMag(A,C);
            ssize += crossMag(C,B);
        }
        {//Faces from 1,1,1
            vec2 A = p011.xy-p111.xy;
            vec2 B = p101.xy-p111.xy;
            vec2 C = p110.xy-p111.xy;
            ssize += crossMag(A,B);
            ssize += crossMag(A,C);
            ssize += crossMag(C,B);
        }
        ssize *= 0.5f;//Half the size since we did both back and front area
        _screenSize = ssize;
    }

    {//Screen box of the grown cube, for the HiZ test
        vec4 firstCorner = MVP * vec4(grownPos, 1);
        mat3x4 edges = mat3x4(MVP)*grownSize;
        _minBB = _maxBB = NDC2SCREEN(firstCorner.xyz/firstCorner.w);
        _reachesBehindCamera = firstCorner.w <= 0.0f;
        for (int i = 1; i < 8; i++) {
            vec4 corner = firstCorner + edges*vec3(i&1, (i>>1)&1, (i>>2)&1);
            vec3 onScreen = NDC2SCREEN(corner.xyz/corner.w);
            _minBB = min(_minBB, onScreen);
            _maxBB = max(_maxBB, onScreen);
            _reachesBehindCamera = _reachesBehindCamera || corner.w <= 0.0f;
        }
    }


    #if defined(TAA) || defined(VOXY_VULKAN)
    vec2 taaValue = getTAA()*0.5f; // Screen UV spans half the NDC interval.
    _minBB.xy += taaValue;
    _maxBB.xy += taaValue;
    #endif

    _minBB = clamp(_minBB, vec3(0), vec3(1));
    _maxBB = clamp(_maxBB, vec3(0), vec3(1));
}

//Checks if the node is implicitly culled (outside frustum)
bool outsideFrustum() {
    return _frustumCulled;// maxW < 16 is a trick where 16 is the near plane

    //|| any(lessThanEqual(minBB, vec3(0.0f, 0.0f, 0.0f))) || any(lessThanEqual(vec3(1.0f, 1.0f, 1.0f), maxBB));
}

bool isCulledByHiz() {
    //if (node22.lodLevel!=0) return false;

    //A corner behind the camera lands at a wrong place on the screen, so there is no box to test:
    // keep the node. The grown cube reaches behind the camera more often than the bare one.
    if (_reachesBehindCamera) return false;

    //Things start breaking down if the area is the entire scree, no idea why, just abort if we hit this case
    //if ((maxBB.xy-minBB.xy)==vec2(1.0f)) return false;
    if (any(lessThan(abs(_maxBB.xy-_minBB.xy-vec2(1.0f)), vec2(0.000001f)))) return false;

    ivec2 ssize = ivec2(packedHizSize>>16,packedHizSize&0xFFFF);
    vec2 size = (_maxBB.xy-_minBB.xy)*ssize;
    float miplevel = log2(max(max(size.x, size.y),1));

    miplevel = floor(miplevel)-1;
    //miplevel = clamp(miplevel, 0, 0);
    miplevel = clamp(miplevel, 0, textureQueryLevels(hizDepthSampler)-1);

    int ml = int(miplevel);
    ssize = max(ivec2(1), ssize>>ml);
    ivec2 mxbb = min(ivec2(ceil(_maxBB.xy*ssize)),ssize-1);
    ivec2 mnbb = ivec2(floor(_minBB.xy*ssize));

    float pointSample = (NEAR*3.0f)-1.0f;
    //float pointSample2 = 0.0f;
    for (int x = mnbb.x; x<=mxbb.x; x++) {
        for (int y = mnbb.y; y<=mxbb.y; y++) {
            float sp = texelFetch(hizDepthSampler, ivec2(x, y), ml).r;
            //pointSample2 = max(sp, pointSample2);
            //sp = mix(sp, pointSample, 0.9999999f<=sp);
            pointSample = REDUCTION(sp, pointSample);
        }
    }
    //pointSample = mix(pointSample, pointSample2, pointSample<=0.000001f);
    float depthTestAgainst;
    #ifdef USE_REVERSE_Z
    depthTestAgainst = _maxBB.z;
    #else
    depthTestAgainst = _minBB.z;
    #endif
    return DEPTH_SCALAR_COMPARE_EQUAL(pointSample,depthTestAgainst);
}



//Returns if we should decend into its children or not
bool shouldDecend() {
    return _screenSize > minSSS;
}

