package com.example.topologyagent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class PodsViewTest {
    @Test
    void readsKubernetesCpuQuantities() {
        assertEquals(250, PodsView.millicores("250m"), 0.001);
        assertEquals(1500, PodsView.millicores("1.5"), 0.001);
        assertEquals(12.5, PodsView.millicores("12500000n"), 0.001);
        assertEquals(3, PodsView.millicores("3000u"), 0.001);
    }

    @Test
    void readsKubernetesMemoryQuantities() {
        assertEquals(300, PodsView.mebibytes("300Mi"), 0.001);
        assertEquals(1024, PodsView.mebibytes("1Gi"), 0.001);
        assertEquals(256, PodsView.mebibytes("262144Ki"), 0.001);
        assertEquals(1, PodsView.mebibytes("1048576"), 0.001);
    }
}
