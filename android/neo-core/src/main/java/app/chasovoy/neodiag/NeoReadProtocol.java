package app.chasovoy.neodiag;

import java.util.Collection;
import java.util.function.Function;

/** Wire format and one-at-a-time sequencing for the confirmed MOYOUNG-V2 reads. */
final class NeoReadProtocol {
    static final int RESPONSE_BYTES = 6;
    private static final int MAGIC_FIRST = 0xFE;
    private static final int MAGIC_SECOND = 0xEA;

    enum Query {
        SLOT("current_dial_slot", 0x29, 1, 127),
        TIME_FORMAT("time_format", 0x27, 0, 1),
        WRIST_RAISE("wrist_raise", 0x28, 0, 1),
        WEATHER_UNIT("weather_unit", 0x8C, 0, 1),
        BACKGROUND_HEART_RATE("background_heart_rate", 0x2F, 0, 127);

        final String key;
        final int opcode;
        final int minimum;
        final int maximum;

        Query(String key, int opcode, int minimum, int maximum) {
            this.key = key;
            this.opcode = opcode;
            this.minimum = minimum;
            this.maximum = maximum;
        }
    }

    static final class Activity {
        final int steps;
        final int distanceRaw;
        final int caloriesRaw;
        final Integer timeRaw;

        Activity(byte[] value) {
            steps = uint24(value, 0);
            distanceRaw = uint24(value, 3);
            caloriesRaw = uint24(value, 6);
            timeRaw = value.length == 12 ? uint24(value, 9) : null;
        }
    }

    static <T> T onlyCandidate(Collection<T> candidates) {
        return candidates.size() == 1 ? candidates.iterator().next() : null;
    }

    static Activity decodeActivity(byte[] value) {
        return value != null && (value.length == 9 || value.length == 12) ? new Activity(value) : null;
    }

    private static int uint24(byte[] value, int offset) {
        return Byte.toUnsignedInt(value[offset]) | Byte.toUnsignedInt(value[offset + 1]) << 8
                | Byte.toUnsignedInt(value[offset + 2]) << 16;
    }

    static int headerFlag(int mtu) {
        if (mtu < 23 || mtu > 517) {
            throw new IllegalArgumentException("invalid MTU");
        }
        int limit = ((Math.min(mtu, 250) - 3) / 4) * 4;
        return limit == 20 ? 0x10 : 0x20;
    }

    static final class Sequence {
        private static final Query[] QUERIES = Query.values();
        private final Query[] queries;
        private final int flag;
        private int queryIndex;
        private long start;
        private long deadline;
        private boolean pending;
        private boolean written;
        private int value = -1;
        private String failure;

        Sequence(int flag) {
            this(flag,QUERIES);
        }
        private Sequence(int flag,Query[] queries){
            if (flag != 0x10 && flag != 0x20) {
                throw new IllegalArgumentException("invalid header flag");
            }
            this.flag = flag;
            this.queries=queries.clone();
        }
        static Sequence weatherUnit(int flag){return new Sequence(flag,new Query[]{Query.WEATHER_UNIT});}

        Query current() {
            return finished() ? null : queries[queryIndex];
        }

        byte[] start(long now, long end) {
            if (failure != null || finished()) {
                return null;
            }
            if (pending || now >= end) {
                stop(pending ? "unexpected_request" : "timeout");
                return null;
            }
            pending = true;
            written = false;
            value = -1;
            start = now;
            deadline = end;
            return new byte[]{(byte) MAGIC_FIRST, (byte) MAGIC_SECOND, (byte) flag, 0x05, (byte) current().opcode};
        }

        void written(long received) {
            if (accept(received)) {
                if (written) {
                    stop("duplicate_write_callback");
                } else {
                    written = true;
                }
            }
        }

        void notified(byte[] reply, long received) {
            if (!accept(received)) {
                return;
            }
            if (value >= 0) {
                stop("duplicate_response");
                return;
            }
            Query query = current();
            if (reply == null || reply.length != RESPONSE_BYTES
                    || Byte.toUnsignedInt(reply[0]) != MAGIC_FIRST || Byte.toUnsignedInt(reply[1]) != MAGIC_SECOND
                    || (reply[2] != 0x10 && reply[2] != 0x20) || reply[3] != RESPONSE_BYTES
                    || Byte.toUnsignedInt(reply[4]) != query.opcode) {
                stop("malformed_response");
                return;
            }
            int decoded = Byte.toUnsignedInt(reply[5]);
            if (decoded < query.minimum || decoded > query.maximum) {
                stop("malformed_response");
                return;
            }
            value = decoded;
        }

        boolean next(long now) {
            if (!accept(now) || !ready()) {
                return false;
            }
            pending = false;
            queryIndex++;
            return true;
        }

        boolean ready() {
            return failure == null && pending && written && value >= 0;
        }

        int responseValue() {
            return value;
        }

        boolean finished() {
            return queryIndex == queries.length;
        }

        String failure() {
            return failure;
        }

        void stop(String reason) {
            if (failure == null) {
                failure = reason;
            }
        }

        private boolean accept(long timestamp) {
            if (failure != null) {
                return false;
            }
            if (!pending || timestamp < start) {
                stop("unexpected_callback");
            } else if (timestamp >= deadline) {
                stop("timeout");
            }
            return failure == null;
        }
    }

    static final class FragmentExchange<T> {
        private final long start;
        private final long deadline;
        private final Function<byte[], T> decoder;
        private boolean written;
        private boolean finished;
        private T response;
        private String failure;

        FragmentExchange(long start, long deadline, Function<byte[], T> decoder) {
            this.start = start;
            this.deadline = deadline;
            this.decoder = decoder;
        }

        void written(long received) {
            if (accept(received)) {
                if (written) {
                    failure = "duplicate_write_callback";
                } else {
                    written = true;
                }
            }
        }

        void notified(byte[] fragment, long received) {
            if (!accept(received)) {
                return;
            }
            if (response != null) {
                failure = "duplicate_response";
                return;
            }
            try {
                response = decoder.apply(fragment);
            } catch (IllegalArgumentException e) {
                failure = e.getMessage() == null ? "malformed_response" : e.getMessage();
            }
        }

        T finish(long now) {
            if (!accept(now) || !ready()) {
                return null;
            }
            finished = true;
            return response;
        }

        boolean ready() {
            return failure == null && !finished && written && response != null;
        }

        boolean assembled() {
            return response != null;
        }

        String failure() {
            return failure;
        }

        private boolean accept(long timestamp) {
            if (failure != null) {
                return false;
            }
            if (finished || timestamp < start) {
                failure = "unexpected_callback";
            } else if (timestamp >= deadline) {
                failure = "timeout";
            }
            return failure == null;
        }
    }

    private NeoReadProtocol() {}
}
