package com.marrow.bridge;

/**
 * Zero-reflection bulk vertex reservation accessor injected onto
 * {@code com.mojang.blaze3d.vertex.BufferBuilder} at class-load time by
 * {@code Mc264RenderAccelHooks}.
 */
public interface MarrowBufferBuilderAccess {
    /**
     * Reserves {@code vertexCount} contiguous vertices of {@code expectedFormat} (each of size
     * {@code expectedVertexSize} bytes) in the underlying {@code ByteBufferBuilder}, updating
     * {@code vertices}, {@code vertexPointer}, and {@code elementsToFill}. Returns the native
     * address of the first reserved vertex, or {@code 0L} when preconditions (building state,
     * format, vertex size, non-LINES topology, complete prior vertex, or vertex limit) are not
     * met.
     */
    long marrow$reserveBulkVertices(Object expectedFormat, int expectedVertexSize, int vertexCount);
}
