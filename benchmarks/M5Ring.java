import com.nexusdb.core.hashing.Sha256;
import com.nexusdb.distributed.HashRing;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public final class M5Ring {
    public static void main(String[] args) {
        var three = List.of("alpha", "beta", "gamma");
        var four = List.of("alpha", "beta", "gamma", "delta");
        int count = 50_000;
        System.out.println("run,vnodes,alpha,beta,gamma,stddev_chunks,max_deviation_percent,remapped_percent");
        for (int trial = 1; trial <= 2; trial++) {
            var keys = new String[count];
            for (int i = 0; i < count; i++) {
                keys[i] = Sha256.hash(("m5-ring-" + trial + "-" + i).getBytes(StandardCharsets.US_ASCII));
            }
            for (int virtualNodes : new int[]{1, 32, 128, 256, 0}) {
                var ring = virtualNodes > 0 ? new HashRing(three, virtualNodes) : null;
                var expanded = virtualNodes > 0 ? new HashRing(four, virtualNodes) : null;
                int[] sizes = new int[3];
                int remapped = 0;
                for (String key : keys) {
                    int before = ring == null ? (int) Long.remainderUnsigned(HashRing.position(key), 3)
                            : three.indexOf(ring.route(key).orElseThrow());
                    int after = expanded == null ? (int) Long.remainderUnsigned(HashRing.position(key), 4)
                            : four.indexOf(expanded.route(key).orElseThrow());
                    sizes[before]++;
                    if (before != after) {
                        remapped++;
                    }
                }
                double mean = count / 3.0;
                double deviation = Math.sqrt(Arrays.stream(sizes).mapToDouble(n -> Math.pow(n - mean, 2)).average().orElseThrow());
                double maximum = Arrays.stream(sizes).mapToDouble(n -> Math.abs(n - mean)).max().orElseThrow();
                System.out.printf(Locale.ROOT, "%d,%s,%d,%d,%d,%.2f,%.2f,%.2f%n", trial,
                        virtualNodes == 0 ? "modulo" : Integer.toString(virtualNodes), sizes[0], sizes[1], sizes[2],
                        deviation, 100 * maximum / mean, 100.0 * remapped / count);
            }
        }
    }
}
