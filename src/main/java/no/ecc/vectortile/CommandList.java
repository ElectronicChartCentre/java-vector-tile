/*****************************************************************
 *  Licensed to the Apache Software Foundation (ASF) under one
 *  or more contributor license agreements.  See the NOTICE file
 *  distributed with this work for additional information
 *  regarding copyright ownership.  The ASF licenses this file
 *  to you under the Apache License, Version 2.0 (the
 *  "License"); you may not use this file except in compliance
 *  with the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing,
 *  software distributed under the License is distributed on an
 *  "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 *  KIND, either express or implied.  See the License for the
 *  specific language governing permissions and limitations
 *  under the License.
 ****************************************************************/
package no.ecc.vectortile;

import java.io.IOException;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.WireFormat;

/**
 * The commands that draw a geometry, in pixels, encoded as the vector tile
 * specification wants them. They are stored in an int array, and boxed only when
 * used as a {@link List}. The list methods do not know about the drawing, so do
 * not go on drawing after changing the list with them.
 * <p>
 * Also used for the tags of a feature, which are written in the same way.
 */
final class CommandList extends AbstractList<Integer> implements RandomAccess {

    private int[] values;
    private int size;

    // the last point added, the next one is relative to it
    private int x = 0;
    private int y = 0;

    // where the current LineTo command is, -1 if there is none
    private int lineToIndex = -1;

    CommandList(int initialCapacity) {
        values = new int[initialCapacity];
    }

    /**
     * @return the given list if it already is a {@link CommandList}, a copy
     *         otherwise.
     */
    static CommandList of(List<Integer> list) {
        if (list instanceof CommandList) {
            return (CommandList) list;
        }
        CommandList copy = new CommandList(list.size());
        for (int value : list) {
            copy.addInt(value);
        }
        return copy;
    }

    void addInt(int value) {
        ensureCapacity(size + 1);
        values[size++] = value;
    }

    /**
     * Starts a new line or ring.
     */
    void moveTo(int newX, int newY) {
        addInt(VectorTileEncoder.commandAndLength(Command.MoveTo, 1));
        addPoint(newX, newY);
        lineToIndex = -1;
    }

    /**
     * Continues the line or ring, does nothing if it already is at the given point.
     */
    void lineTo(int newX, int newY) {
        if (isAt(newX, newY)) {
            return;
        }
        if (lineToIndex == -1) {
            lineToIndex = size;
            addInt(VectorTileEncoder.commandAndLength(Command.LineTo, 0));
        }
        int length = (size - lineToIndex - 1) / 2;
        values[lineToIndex] = VectorTileEncoder.commandAndLength(Command.LineTo, length + 1);
        addPoint(newX, newY);
    }

    void closePath() {
        addInt(VectorTileEncoder.commandAndLength(Command.ClosePath, 1));
    }

    /**
     * Adds just the point, for a command that is already in the list.
     */
    void addPoint(int newX, int newY) {
        // delta, then zigzag
        addInt(VectorTileEncoder.zigZagEncode(newX - x));
        addInt(VectorTileEncoder.zigZagEncode(newY - y));
        x = newX;
        y = newY;
    }

    boolean isAt(int otherX, int otherY) {
        return x == otherX && y == otherY;
    }

    /**
     * Writes the list as a packed protobuf field, or nothing if it is empty.
     */
    void writePackedField(CodedOutputStream out, int field) throws IOException {
        if (size == 0) {
            return;
        }
        int length = 0;
        for (int i = 0; i < size; i++) {
            length += CodedOutputStream.computeUInt32SizeNoTag(values[i]);
        }

        out.writeTag(field, WireFormat.WIRETYPE_LENGTH_DELIMITED);
        out.writeUInt32NoTag(length);
        for (int i = 0; i < size; i++) {
            out.writeUInt32NoTag(values[i]);
        }
    }

    @Override
    public Integer get(int index) {
        checkIndex(index, size);
        return values[index];
    }

    @Override
    public Integer set(int index, Integer value) {
        Integer old = get(index);
        values[index] = value;
        return old;
    }

    @Override
    public void add(int index, Integer value) {
        checkIndex(index, size + 1);
        modCount++;
        ensureCapacity(size + 1);
        System.arraycopy(values, index, values, index + 1, size - index);
        values[index] = value;
        size++;
    }

    @Override
    public Integer remove(int index) {
        Integer old = get(index);
        modCount++;
        size--;
        System.arraycopy(values, index + 1, values, index, size - index);
        return old;
    }

    @Override
    public int size() {
        return size;
    }

    private void ensureCapacity(int capacity) {
        if (capacity > values.length) {
            values = Arrays.copyOf(values, Math.max(capacity, values.length * 2));
        }
    }

    private static void checkIndex(int index, int limit) {
        if (index < 0 || index >= limit) {
            throw new IndexOutOfBoundsException("Index: " + index + ", limit: " + limit);
        }
    }
}
