import java.util.HashMap;
import java.util.HashSet;

final class StudentWorker {
    private enum Status { PAID, PENDING, CANCELLED }

    private record Order(String id, String category, long amount, Status status) {}

    static int partition(String category, int partitions) {
        return Math.floorMod(category.hashCode(), partitions);
    }

    private static Order parseOrder(String row) {
        String[] fields = row.split(",", -1);
        if (fields.length != 4 || fields[0].isBlank() || fields[1].isBlank()) {
            return null;
        }
        if (!fields[2].matches("[0-9]+")) {
            return null;
        }
        try {
            return new Order(fields[0], fields[1], Long.parseLong(fields[2]), Status.valueOf(fields[3]));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static void map(Broker.Chunk chunk, int partitions, int level, Broker broker) throws Exception {
        var sums = new HashMap<String, Long>();
        for (String row : chunk.rows()) {
            Order order = parseOrder(row);
            if (order == null) {
                broker.dlq(row);
                continue;
            }
            if (order.status() != Status.PAID) {
                continue;
            }
            String category = order.category();
            if (level == 1) {
                broker.append(partition(category, partitions), order.id(), category, order.amount());
            } else {
                sums.put(category, sums.getOrDefault(category, 0L) + order.amount());
            }
        }

        for (var entry : sums.entrySet()) {
            String category = entry.getKey();
            String key = chunk.id() + ":" + category;
            broker.append(partition(category, partitions), key, category, entry.getValue());
        }
        broker.ack(chunk.tag());
    }

    static void reduce(int partition, int level, Broker broker) throws Exception {
        var sums = new HashMap<String, Long>();
        var seen = new HashSet<String>();
        int offset = broker.offset(partition);

        while (true) {
            var batch = broker.read(partition, offset, 100);
            if (batch.state() == Broker.State.EOF) {
                break;
            }
            if (batch.state() == Broker.State.WAIT) {
                Thread.sleep(5);
                continue;
            }

            for (var record : batch.records()) {
                if (seen.add(record.key())) {
                    var category = record.category();
                    sums.put(category, sums.getOrDefault(category, 0L) + record.value());
                }
                offset = record.offset() + 1;
            }
            broker.commit(partition, offset);
        }

        for (var entry : sums.entrySet()) {
            if (entry.getValue() != 0) {
                broker.result(partition, entry.getKey(), entry.getValue());
            }
        }
    }
}
