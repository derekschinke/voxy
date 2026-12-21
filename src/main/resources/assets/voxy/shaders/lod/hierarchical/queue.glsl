#define SENTINAL_OUT_OF_BOUNDS uint(-1)

#ifdef VOXY_VULKAN
layout(push_constant) uniform PushConstants { uint queueIdx; };
#else
layout(location = NODE_QUEUE_INDEX_BINDING) uniform uint queueIdx;
#endif

layout(binding = NODE_QUEUE_META_BINDING, std430) restrict buffer NodeQueueMeta {
    uvec4 nodeQueueMetadata[MAX_ITERATIONS];
};

layout(binding = NODE_QUEUE_SOURCE_BINDING, std430) restrict readonly buffer NodeQueueSource {
    uint[] nodeQueueSource;
};

layout(binding = NODE_QUEUE_SINK_BINDING, std430) restrict writeonly buffer NodeQueueSink {
    uint[] nodeQueueSink;
};

uint getCurrentNode() {
    if (nodeQueueMetadata[queueIdx].w <= gl_GlobalInvocationID.x) {
        return SENTINAL_OUT_OF_BOUNDS;
    }
    return nodeQueueSource[gl_GlobalInvocationID.x];
}


uint nodePushIndex;
bool pushNodesInit(uint nodeCount) {
    if (queueIdx >= MAX_ITERATIONS - 1) return false;
    uint index = atomicAdd(nodeQueueMetadata[queueIdx+1].w, nodeCount);
    // Reserve a whole sibling group or keep its parent visible. Consumers cannot
    // run until the next dispatch, when the counter has been clamped back.
    uint end = index + nodeCount;
    if (end > nodeQueueSink.length()) {
        atomicMin(nodeQueueMetadata[queueIdx+1].w, index);
        return false;
    }
    // A workgroup consumes LOCAL_SIZE nodes, not one group per parent.
    atomicMax(nodeQueueMetadata[queueIdx+1].x, (end + LOCAL_SIZE_MSK) >> LOCAL_SIZE_BITS);
    nodePushIndex = index;
    return true;
}

void pushNode(uint nodeId) {
    nodeQueueSink[nodePushIndex++] = nodeId;
}

#define SIMPLE_QUEUE(type, name, bindingIndex) layout(binding = bindingIndex, std430) restrict buffer name##Struct { \
    type name##Index; \
    type##[] name; \
};
