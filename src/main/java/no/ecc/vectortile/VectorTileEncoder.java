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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;

import org.locationtech.jts.algorithm.Area;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.CoordinateSequence;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryCollection;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.MultiLineString;
import org.locationtech.jts.geom.MultiPoint;
import org.locationtech.jts.geom.MultiPolygon;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.geom.TopologyException;
import org.locationtech.jts.geom.impl.CoordinateArraySequence;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.locationtech.jts.geom.util.GeometryFixer;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKTReader;
import org.locationtech.jts.precision.GeometryPrecisionReducer;
import org.locationtech.jts.simplify.DouglasPeuckerSimplifier;
import org.locationtech.jts.simplify.TopologyPreservingSimplifier;

import vector_tile.VectorTile;
import vector_tile.VectorTile.Tile.GeomType;

public class VectorTileEncoder {

    private final Map<String, Layer> layers = new LinkedHashMap<String, Layer>();

    private final int extent;
    
    private final double minimumLength;
    
    private final double minimumArea;

    protected final Geometry clipGeometry;
    
    protected final Envelope clipEnvelope;
    
    protected final PreparedGeometry clipGeometryPrepared;

    private final boolean autoScale;

    private long autoincrement;

    private final boolean autoincrementIds;
    
    private final double simplificationDistanceTolerance;
    
    private final GeometryFactory gf = new GeometryFactory();

    /**
     * Create a {@link VectorTileEncoder} with the default extent of 4096 and
     * clip buffer of 8.
     */
    public VectorTileEncoder() {
        this(4096, 8, true);
    }

    /**
     * Create a {@link VectorTileEncoder} with the given extent and a clip
     * buffer of 8.
     * 
     * @param extent a int to specify vector tile extent. 4096 is a good value.
     */
    public VectorTileEncoder(int extent) {
        this(extent, 8, true);
    }

    public VectorTileEncoder(int extent, int clipBuffer, boolean autoScale) {
        this(extent, clipBuffer, autoScale, false);
    }
    
    public VectorTileEncoder(int extent, int clipBuffer, boolean autoScale, boolean autoincrementIds) {
        this(extent, clipBuffer, autoScale, autoincrementIds, -1.0);
    }

    /**
     * Create a {@link VectorTileEncoder} with the given extent value.
     * <p>
     * The extent value control how detailed the coordinates are encoded in the
     * vector tile. 4096 is a good default, 256 can be used to reduce density.
     * <p>
     * The clip buffer value control how large the clipping area is outside of the
     * tile for geometries. 0 means that the clipping is done at the tile border. 8
     * is a good default.
     *
     * @param extent
     *            a int with extent value. 4096 is a good value.
     * @param clipBuffer
     *            a int with clip buffer size for geometries. 8 is a good value.
     * @param autoScale
     *            when true, the encoder expects coordinates in the 0..255 range and
     *            will scale them automatically to the 0..extent-1 range before
     *            encoding. when false, the encoder expects coordinates in the
     *            0..extent-1 range.
     * @param autoincrementIds 
     *            when true the vector tile feature id is auto incremented when using 
     *            {@link #addFeature(String, Map, Geometry)}
     * @param simplificationDistanceTolerance
     *            a positive double representing the distance tolerance to be used
     *            for non-points before (optional) scaling and encoding. A value
     *            &lt;=0 will prevent simplifying geometry. 0.1 seems to be a good
     *            value when {@code autoScale} is turned on.
     */
    public VectorTileEncoder(int extent, int clipBuffer, boolean autoScale, boolean autoincrementIds, double simplificationDistanceTolerance) {
        this.extent = extent;
        this.autoScale = autoScale;
        this.minimumLength = autoScale ? (256.0 / extent) : 1.0;
        this.minimumArea = this.minimumLength * this.minimumLength;
        this.autoincrementIds = autoincrementIds;
        this.autoincrement = 1;
        this.simplificationDistanceTolerance = simplificationDistanceTolerance;

        final int size = autoScale ? 256 : extent;
        clipGeometry = createTileEnvelope(clipBuffer, size);
        clipEnvelope = clipGeometry.getEnvelopeInternal();
        clipGeometryPrepared = PreparedGeometryFactory.prepare(clipGeometry);
    }

    private static Geometry createTileEnvelope(int buffer, int size) {
        Coordinate[] coords = new Coordinate[5];
        coords[0] = new Coordinate(0 - buffer, size + buffer);
        coords[1] = new Coordinate(size + buffer, size + buffer);
        coords[2] = new Coordinate(size + buffer, 0 - buffer);
        coords[3] = new Coordinate(0 - buffer, 0 - buffer);
        coords[4] = coords[0];
        return new GeometryFactory().createPolygon(coords);
    }

    public void addFeature(String layerName, Map<String, ?> attributes, Geometry geometry) {
        this.addFeature(layerName, attributes, geometry, this.autoincrementIds ? this.autoincrement++ : -1);
    }
    
    /**
     * Add a feature with layer name (typically feature type name), some attributes
     * and a Geometry. The Geometry must be in "pixel" space 0,0 upper left and
     * 256,256 lower right.
     * <p>
     * For optimization, geometries will be clipped and simplified. Features with
     * geometries outside of the tile will be skipped.
     *
     * @param layerName a {@link String} with the vector tile layer name.
     * @param attributes a {@link Map} with the vector tile feature attributes.
     * @param geometry a {@link Geometry} for the vector tile feature. It is encoded
     *            right away, later changes to it do not affect the tile.
     * @param id a long with the vector tile feature id field.
     */
    public void addFeature(String layerName, Map<String, ?> attributes, Geometry geometry, long id) {

        // skip small Polygon/LineString.
        if (geometry instanceof MultiPolygon && geometry.getArea() < minimumArea) {
            return;
        }
        if (geometry instanceof Polygon && geometry.getArea() < minimumArea) {
            return;
        }
        if (geometry instanceof LineString && geometry.getLength() < minimumLength) {
            return;
        }

        // special handling of GeometryCollection. subclasses are not handled here.
        if (geometry.getClass().equals(GeometryCollection.class)) {
            for (int i = 0; i < geometry.getNumGeometries(); i++) {
                Geometry subGeometry = geometry.getGeometryN(i);
                // keeping the id. any better suggestion?
                addFeature(layerName, attributes, subGeometry, id);
            }
            return;
        }
        
        // About to simplify and clip. Looks like simplification before clipping is
        // faster than clipping before simplification
        
        // simplify non-points
        if (simplificationDistanceTolerance > 0.0 && !(geometry instanceof Point)) {
            if (geometry instanceof LineString || geometry instanceof MultiLineString) {
                geometry = DouglasPeuckerSimplifier.simplify(geometry, simplificationDistanceTolerance);
            } else if (geometry instanceof Polygon || geometry instanceof MultiPolygon) {
                Geometry simplified = DouglasPeuckerSimplifier.simplify(geometry, simplificationDistanceTolerance);
                // extra check to prevent polygon converted to line
                if (simplified instanceof Polygon || simplified instanceof MultiPolygon) {
                    geometry = simplified;
                } else {
                    geometry = TopologyPreservingSimplifier.simplify(geometry, simplificationDistanceTolerance);
                }
            } else {
                geometry = TopologyPreservingSimplifier.simplify(geometry, simplificationDistanceTolerance);
            }
        }
        
        // clip geometry
        if (geometry instanceof Point) {
            if (!clipCovers(geometry)) {
                return;
            }
        } else {
            geometry = clipGeometry(geometry);
        }

        // no need to add empty geometry
        if (geometry == null || geometry.isEmpty()) {
            return;
        }

        // extra check for GeometryCollection after clipping as it can cause
        // GeometryCollection. Subclasses not handled here.
        if (geometry.getClass().equals(GeometryCollection.class)) {
            for (int i = 0; i < geometry.getNumGeometries(); i++) {
                Geometry subGeometry = geometry.getGeometryN(i);
                // keeping the id. any better suggestion?
                addFeature(layerName, attributes, subGeometry, id);
            }
            return;
        }

        Layer layer = layers.get(layerName);
        if (layer == null) {
            layer = new Layer(layerName);
            layers.put(layerName, layer);
        }

        this.autoincrement = Math.max(this.autoincrement, id + 1);

        CommandList tags = new CommandList(attributes.size() * 2);
        for (Map.Entry<String, ?> e : attributes.entrySet()) {
            // skip attribute without value
            if (e.getValue() == null) {
                continue;
            }
            tags.addInt(layer.key(e.getKey()));
            tags.addInt(layer.value(e.getValue()));
        }

        CommandList commands = commands(geometry);

        // Extra step to parse and check validity and try to repair.
        // The commands are copied only if an override returns another type of list.
        commands = CommandList.of(validateAndRepairCommands(commands, geometry));

        // skip features with no geometry commands
        if (commands.isEmpty()) {
            return;
        }

        layer.addFeature(id, tags, toGeomType(geometry), commands);
    }

    /**
     * A short circuit clip to the tile extent (tile boundary + buffer) for
     * points to improve performance. This method can be overridden to change
     * clipping behavior. See also {@link #clipGeometry(Geometry)}.
     * 
     * @param geom a {@link Geometry} to check for "covers"
     * @return a boolean true when the current clip geometry covers the given geom.
     */
    protected boolean clipCovers(Geometry geom) {
        if (geom instanceof Point) {
            Point p = (Point) geom;
            return clipGeometry.getEnvelopeInternal().covers(p.getCoordinate());
        }
        return clipEnvelope.covers(geom.getEnvelopeInternal());
    }

    /**
     * Clip geometry according to buffer given at construct time. This method
     * can be overridden to change clipping behavior. See also
     * {@link #clipCovers(Geometry)}.
     *
     * @param geometry a {@link Geometry} to check for intersection with the current clip geometry
     * @return a boolean true when current clip geometry intersects with the given geometry.
     */
    protected Geometry clipGeometry(Geometry geometry) {
        try {
            if (clipEnvelope.contains(geometry.getEnvelopeInternal())) {
                return geometry;
            }
            
            Geometry original = geometry;
            geometry = clipGeometry.intersection(original);

            // some times a intersection is returned as an empty geometry.
            // going via wkt fixes the problem.
            if (geometry.isEmpty() && clipGeometryPrepared.intersects(original)) {
                Geometry originalViaWkt = new WKTReader().read(original.toText());
                geometry = clipGeometry.intersection(originalViaWkt);
            }

            return geometry;
        } catch (TopologyException e) {
            // could not intersect. original geometry will be used instead.
            return geometry;
        } catch (ParseException e1) {
            // could not encode/decode WKT. original geometry will be used
            // instead.
            return geometry;
        }
    }

    /**
     * Validate and potentially repair the given {@link List} of commands for the
     * given {@link Geometry}. Will return a {@link List} of the validated and/or
     * repaired commands. Called once for each feature, when it is added.
     * <p>
     * This can be overridden to change behavior. By returning just the incoming
     * {@link List} of commands instead, the encoding will be faster, but
     * potentially less safe.
     * 
     * @param commands
     * @param geometry
     * @return
     */
    protected List<Integer> validateAndRepairCommands(List<Integer> commands, Geometry geometry) {
        if (commands.isEmpty()) {
            return commands;
        }

        GeomType geomType = toGeomType(geometry);
        if (simplificationDistanceTolerance > 0.0 && geomType == GeomType.POLYGON) {
            double scale = autoScale ? (extent / 256.0) : 1.0;
            Geometry decodedGeometry = VectorTileDecoder.decodeGeometry(gf, geomType, commands, scale);
            if (!isValid(decodedGeometry)) {
                // Invalid. Try more simplification and without preserving topology.
                geometry = DouglasPeuckerSimplifier.simplify(geometry, simplificationDistanceTolerance * 2.0);

                // check again
                decodedGeometry = VectorTileDecoder.decodeGeometry(gf, geomType, commands, scale);
                if (!isValid(decodedGeometry)) {
                    // second attempt at fixing is to see if snapping to integer is causing problems

                    Geometry geom = geometry;
                    if (autoScale) {
                        AffineTransformation transform = new AffineTransformation();
                        transform.scale(scale, scale);
                        geom = transform.transform(geometry);
                    }

                    PrecisionModel integerPrecision = new PrecisionModel(1.0);
                    Geometry quantized = GeometryPrecisionReducer.reducePointwise(geom, integerPrecision);
                    if (!quantized.isValid()) {
                        Geometry fixed = GeometryFixer.fix(quantized);

                        if (autoScale) {
                            AffineTransformation inverse = new AffineTransformation();
                            inverse.scale(1.0 / scale, 1.0 / scale);

                            geometry = inverse.transform(fixed);
                        }
                    }
                }

                if (geometry.isEmpty()) {
                    Collections.emptyList();
                }
                geomType = toGeomType(geometry);
                return commands(geometry);
            }
        }

        return commands;
    }

    /**
     * @return a byte array with the vector tile
     */
    public byte[] encode() {
        try {
            return encodeLayers();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private byte[] encodeLayers() throws IOException {

        ByteString.Output tileBytes = ByteString.newOutput();
        CodedOutputStream tileOut = CodedOutputStream.newInstance(tileBytes);

        for (Layer layer : layers.values()) {

            // everything but the name and the features, which are already encoded
            VectorTile.Tile.Layer.Builder tileLayer = VectorTile.Tile.Layer.newBuilder();
            
            tileLayer.setVersion(2);

            tileLayer.addAllKeys(layer.keys());

            for (Object value : layer.values()) {
                VectorTile.Tile.Value.Builder tileValue = VectorTile.Tile.Value.newBuilder();
                if (value instanceof String) {
                    tileValue.setStringValue((String) value);
                } else if (value instanceof Integer) {
                    tileValue.setSintValue(((Integer) value).intValue());
                } else if (value instanceof Long) {
                    tileValue.setSintValue(((Long) value).longValue());
                } else if (value instanceof Float) {
                    tileValue.setFloatValue(((Float) value).floatValue());
                } else if (value instanceof Double) {
                    tileValue.setDoubleValue(((Double) value).doubleValue());
                } else if (value instanceof BigDecimal) {
                    tileValue.setStringValue(value.toString());
                } else if (value instanceof Number) {
                    tileValue.setDoubleValue(((Number) value).doubleValue());
                } else if (value instanceof Boolean) {
                    tileValue.setBoolValue(((Boolean) value).booleanValue());
                } else {
                    tileValue.setStringValue(value.toString());
                }
                tileLayer.addValues(tileValue.build());
            }

            tileLayer.setExtent(extent);

            // partial, because the required name is not in this message
            ByteString encoded = layer.nameAndFeatures().concat(tileLayer.buildPartial().toByteString());
            tileOut.writeBytes(VectorTile.Tile.LAYERS_FIELD_NUMBER, encoded);

        }

        tileOut.flush();
        return tileBytes.toByteString().toByteArray();
    }

    private static final boolean isValid(Geometry geometry) {
        try {
            return geometry.isValid();
        } catch (RuntimeException e) {
            return false;
        }
    }

    static VectorTile.Tile.GeomType toGeomType(Geometry geometry) {
        if (geometry instanceof Point) {
            return VectorTile.Tile.GeomType.POINT;
        }
        if (geometry instanceof MultiPoint) {
            return VectorTile.Tile.GeomType.POINT;
        }
        if (geometry instanceof LineString) {
            return VectorTile.Tile.GeomType.LINESTRING;
        }
        if (geometry instanceof MultiLineString) {
            return VectorTile.Tile.GeomType.LINESTRING;
        }
        if (geometry instanceof Polygon) {
            return VectorTile.Tile.GeomType.POLYGON;
        }
        if (geometry instanceof MultiPolygon) {
            return VectorTile.Tile.GeomType.POLYGON;
        }
        return VectorTile.Tile.GeomType.UNKNOWN;
    }

    static boolean shouldClosePath(Geometry geometry) {
        return (geometry instanceof Polygon) || (geometry instanceof LinearRing);
    }

    CommandList commands(Geometry geometry) {
        
        // enough for a single path, grows if the geometry has more parts or rings
        CommandList commands = new CommandList(geometry.getNumPoints() * 2 + 3);

        if (geometry instanceof MultiLineString) {
            addCommands(commands, (MultiLineString) geometry);
        } else if (geometry instanceof Polygon) {
            addCommands(commands, (Polygon) geometry);
        } else if (geometry instanceof MultiPolygon) {
            addCommands(commands, (MultiPolygon) geometry);
        } else if (geometry instanceof LineString) {
            CoordinateSequence cs = ((LineString) geometry).getCoordinateSequence();
            if (shouldClosePath(geometry)) {
                addRing(commands, cs, false);
            } else {
                addLine(commands, cs);
            }
        } else if (geometry instanceof MultiPoint) {
            addPoints(commands, geometry.getCoordinates());
        } else {
            addLine(commands, new CoordinateArraySequence(geometry.getCoordinates()));
        }

        return commands;
    }
    
    private void addCommands(CommandList commands, MultiLineString mls) {
        for (int i = 0; i < mls.getNumGeometries(); i++) {
            CoordinateSequence line = ((LineString) mls.getGeometryN(i)).getCoordinateSequence();
            // a line with all identical points (after Math.round()) would be a single move_to
            // command, which is not valid according to the vector tile specifications.
            // (https://github.com/mapbox/vector-tile-spec/tree/master/2.1#4343-linestring-geometry-type)
            if (!isSinglePixel(line)) {
                addLine(commands, line);
            }
        }
    }

    private boolean isSinglePixel(CoordinateSequence cs) {
        for (int i = 1; i < cs.size(); i++) {
            if (toPixel(cs.getX(i)) != toPixel(cs.getX(0)) || toPixel(cs.getY(i)) != toPixel(cs.getY(0))) {
                return false;
            }
        }
        return true;
    }
    
    private void addCommands(CommandList commands, MultiPolygon mp) {
        for (int i = 0; i < mp.getNumGeometries(); i++) {
            Polygon polygon = (Polygon) mp.getGeometryN(i);
            addCommands(commands, polygon);
        }
    }
    
    private void addCommands(CommandList commands, Polygon polygon) {

        // According to the vector tile specification, the exterior ring of a polygon
        // must be in clockwise order, while the interior ring in counter-clockwise order.
        // In the tile coordinate system, Y axis is positive down.
        //
        // However, in geographic coordinate system, Y axis is positive up.
        // Therefore, we must reverse the coordinates.
        // So, the code below will make sure that exterior ring is in counter-clockwise order
        // and interior ring in clockwise order.
        CoordinateSequence exteriorRing = polygon.getExteriorRing().getCoordinateSequence();
        addRing(commands, exteriorRing, Area.ofRingSigned(exteriorRing) > 0);

        for (int i = 0; i < polygon.getNumInteriorRing(); i++) {
            CoordinateSequence interiorRing = polygon.getInteriorRingN(i).getCoordinateSequence();
            addRing(commands, interiorRing, Area.ofRingSigned(interiorRing) < 0);
        }
    }

    /**
     * // // // Ex.: MoveTo(3, 6), LineTo(8, 12), LineTo(20, 34), ClosePath //
     * Encoded as: [ 9 3 6 18 5 6 12 22 15 ] // == command type 7 (ClosePath),
     * length 1 // ===== relative LineTo(+12, +22) == LineTo(20, 34) // ===
     * relative LineTo(+5, +6) == LineTo(8, 12) // == [00010 010] = command type
     * 2 (LineTo), length 2 // === relative MoveTo(+3, +6) // == [00001 001] =
     * command type 1 (MoveTo), length 1 // Commands are encoded as uint32
     * varints, vertex parameters are // encoded as sint32 varints (zigzag).
     * Vertex parameters are // also encoded as deltas to the previous position.
     * The original // position is (0,0)
     *
     * @param cs
     * @return
     */
    CommandList commands(Coordinate[] cs, boolean closePathAtEnd) {
        return commands(cs, closePathAtEnd, false);
    }

    CommandList commands(Coordinate[] cs, boolean closePathAtEnd, boolean multiPoint) {
        CommandList commands = new CommandList(cs.length * 2 + 3);
        if (multiPoint) {
            addPoints(commands, cs);
        } else if (closePathAtEnd) {
            addRing(commands, new CoordinateArraySequence(cs), false);
        } else {
            addLine(commands, new CoordinateArraySequence(cs));
        }
        return commands;
    }

    private void addPoints(CommandList commands, Coordinate[] cs) {
        if (cs.length == 0) {
            return;
        }

        int moveToIndex = commands.size();
        commands.addInt(commandAndLength(Command.MoveTo, 0));
        for (int i = 0; i < cs.length; i++) {
            int x = toPixel(cs[i].x);
            int y = toPixel(cs[i].y);
            // prevent point equal to the previous
            if (i == 0 || !commands.isAt(x, y)) {
                commands.addPoint(x, y);
            }
        }
        int count = (commands.size() - moveToIndex - 1) / 2;
        commands.set(moveToIndex, commandAndLength(Command.MoveTo, count));
    }

    private void addLine(CommandList commands, CoordinateSequence cs) {
        if (cs.size() == 0) {
            return;
        }

        commands.moveTo(toPixel(cs.getX(0)), toPixel(cs.getY(0)));
        for (int i = 1; i < cs.size(); i++) {
            commands.lineTo(toPixel(cs.getX(i)), toPixel(cs.getY(i)));
        }
    }

    /**
     * @param reverse true to go from the last coordinate to the first
     */
    private void addRing(CommandList commands, CoordinateSequence cs, boolean reverse) {
        if (cs.size() == 0) {
            return;
        }

        int last = cs.size() - 1;
        int start = reverse ? last : 0;
        int step = reverse ? -1 : 1;

        // prevent double closing
        boolean closed = cs.getX(0) == cs.getX(last) && cs.getY(0) == cs.getY(last);
        int count = closed ? last : cs.size();

        commands.moveTo(toPixel(cs.getX(start)), toPixel(cs.getY(start)));
        for (int i = 1; i < count; i++) {
            int index = start + i * step;
            commands.lineTo(toPixel(cs.getX(index)), toPixel(cs.getY(index)));
        }
        commands.closePath();
    }

    private int toPixel(double ordinate) {
        double scale = autoScale ? (extent / 256.0) : 1.0;
        return (int) Math.round(ordinate * scale);
    }

    static int commandAndLength(int command, int repeat) {
        return repeat << 3 | command;
    }

    static int zigZagEncode(int n) {
        // https://developers.google.com/protocol-buffers/docs/encoding#types
        return (n << 1) ^ (n >> 31);
    }

    private static final class Layer {

        private final ByteString.Output layerBytes = ByteString.newOutput();
        private final CodedOutputStream layerOut = CodedOutputStream.newInstance(layerBytes);

        // the feature being written, reused for all the features of the layer
        private final ByteArrayOutputStream featureBytes = new ByteArrayOutputStream();
        private final CodedOutputStream featureOut = CodedOutputStream.newInstance(featureBytes);

        private final Map<String, Integer> keys = new LinkedHashMap<String, Integer>();
        private final Map<Object, Integer> values = new LinkedHashMap<Object, Integer>();

        Layer(String name) {
            try {
                layerOut.writeString(VectorTile.Tile.Layer.NAME_FIELD_NUMBER, name);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        public Integer key(String key) {
            Integer i = keys.get(key);
            if (i == null) {
                i = Integer.valueOf(keys.size());
                keys.put(key, i);
            }
            return i;
        }

        public List<String> keys() {
            return new ArrayList<String>(keys.keySet());
        }

        public Integer value(Object value) {
            Integer i = values.get(value);
            if (i == null) {
                i = Integer.valueOf(values.size());
                values.put(value, i);
            }
            return i;
        }

        public List<Object> values() {
            return Collections.unmodifiableList(new ArrayList<Object>(values.keySet()));
        }

        public ByteString nameAndFeatures() throws IOException {
            layerOut.flush();
            return layerBytes.toByteString();
        }

        /**
         * Encodes the feature right away, so that its geometry does not have to be
         * kept until the tile is complete. Writing the fields one by one is faster
         * than building a protobuf message for each feature.
         */
        public void addFeature(long id, CommandList tags, GeomType geomType, CommandList geometry) {
            try {
                if (id >= 0) {
                    featureOut.writeUInt64(VectorTile.Tile.Feature.ID_FIELD_NUMBER, id);
                }
                tags.writePackedField(featureOut, VectorTile.Tile.Feature.TAGS_FIELD_NUMBER);
                featureOut.writeEnum(VectorTile.Tile.Feature.TYPE_FIELD_NUMBER, geomType.getNumber());
                geometry.writePackedField(featureOut, VectorTile.Tile.Feature.GEOMETRY_FIELD_NUMBER);
                featureOut.flush();

                layerOut.writeByteArray(VectorTile.Tile.Layer.FEATURES_FIELD_NUMBER, featureBytes.toByteArray());
                featureBytes.reset();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
