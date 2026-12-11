/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.hadoop.hbase.unsafe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class TestHBasePlatformDependent {

  @Test
  public void testUsableMethods() {
    FakeUnsafe unsafe = new FakeUnsafe();
    assertTrue(unsafe.checkAvailable());
    assertEquals(new HashSet<>(Arrays.asList(UnsafeMethods.class.getDeclaredMethods())),
      unsafe.calls);
    assertEquals(1, unsafe.allocations);
    assertEquals(1, unsafe.frees);
    assertFalse(unsafe.allocated);
  }

  @Test
  public void testMethodsPresentButDenied() {
    for (Method method : UnsafeMethods.class.getDeclaredMethods()) {
      FakeUnsafe unsafe = new FakeUnsafe();
      unsafe.denied.add(method);
      assertFalse(method.toString(), unsafe.checkAvailable());
      assertTrue(method.toString(), unsafe.calls.contains(method));
      assertEquals(method.toString(), unsafe.allocations, unsafe.frees);
    }
  }

  @Test
  public void testZeroAddressNotDereferenced() {
    FakeUnsafe unsafe = new FakeUnsafe();
    unsafe.zeroAddress = true;
    assertFalse(unsafe.checkAvailable());
    assertEquals(0, unsafe.nativeAccesses);
    assertEquals(0, unsafe.allocations);
    assertEquals(0, unsafe.frees);
  }

  @Test
  public void testMissingMethod() {
    assertFalse(HBasePlatformDependent.checkAvailable(Object.class, new Object()));
  }

  @Test
  public void testWarningIdentifiesUnavailableMethod() throws Exception {
    HBasePlatformDependent.isUnsafeAvailable();
    for (Method method : UnsafeMethods.class.getDeclaredMethods()) {
      FakeUnsafe unsafe = new FakeUnsafe();
      unsafe.denied.add(method);
      String warning = captureWarning(UnsafeMethods.class, unsafe.proxy());
      assertTrue(warning, warning.contains(method.toString()));
      assertTrue(warning, warning.contains("exists but failed when invoked"));
    }
    String warning = captureWarning(Object.class, new Object());
    assertTrue(warning, warning.contains("java.lang.Object.arrayBaseOffset(java.lang.Class)"));
    assertTrue(warning, warning.contains("required method does not exist"));
  }

  private static String captureWarning(Class<?> clazz, Object unsafe) throws Exception {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    PrintStream previous = System.err;
    try (PrintStream capture = new PrintStream(output, true, "UTF-8")) {
      try {
        System.setErr(capture);
        assertFalse(HBasePlatformDependent.checkAvailable(clazz, unsafe));
      } finally {
        System.setErr(previous);
      }
    }
    return output.toString("UTF-8").split("\n", 2)[0];
  }

  @Test
  public void testCleanupWhenProbeAndCleanupBothFail() throws Exception {
    FakeUnsafe unsafe = new FakeUnsafe();
    unsafe.denied.add(UnsafeMethods.class.getDeclaredMethod("getLong", long.class));
    unsafe.denied.add(UnsafeMethods.class.getDeclaredMethod("freeMemory", long.class));
    assertFalse(unsafe.checkAvailable());
    assertEquals(1, unsafe.allocations);
    assertEquals(1, unsafe.frees);
  }

  @Test
  public void testAllowedInFreshJvm() throws Exception {
    checkInFreshJvm(true);
  }

  @Test
  public void testDeniedInFreshJvm() throws Exception {
    assumeTrue(javaVersion() >= 24);
    checkInFreshJvm(false);
  }

  private static int javaVersion() {
    String version = System.getProperty("java.specification.version");
    return Integer.parseInt(version.startsWith("1.") ? version.substring(2) : version);
  }

  private static void checkInFreshJvm(boolean expected) throws Exception {
    List<String> command = new ArrayList<>();
    command.add(new File(System.getProperty("java.home"), "bin/java").getPath());
    if (javaVersion() >= 24) {
      command.add("--sun-misc-unsafe-memory-access=" + (expected ? "allow" : "deny"));
    }
    command.add("-cp");
    command
      .add(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
    command.add(AvailabilityCheck.class.getName());
    command.add(Boolean.toString(expected));
    File output = File.createTempFile("unsafe-availability-", ".log");
    Process process = null;
    try {
      process =
        new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output).start();
      boolean finished = process.waitFor(30, TimeUnit.SECONDS);
      assertTrue("Availability probe timed out", finished);
      String log = new String(Files.readAllBytes(output.toPath()), StandardCharsets.UTF_8);
      assertEquals(log, 0, process.exitValue());
    } finally {
      if (process != null) {
        process.destroyForcibly();
      }
      Files.deleteIfExists(output.toPath());
    }
  }

  public static final class AvailabilityCheck {

    public static void main(String[] args) {
      boolean expected = Boolean.parseBoolean(args[0]);
      for (int i = 0; i < 2; i++) {
        if (HBasePlatformDependent.isUnsafeAvailable() != expected) {
          throw new AssertionError("Expected Unsafe availability: " + expected);
        }
        if (!expected && HBasePlatformDependent.unaligned()) {
          throw new AssertionError("Unaligned access must be disabled when Unsafe is unavailable");
        }
      }
    }
  }

  public interface UnsafeMethods {
    int arrayBaseOffset(Class<?> type);

    void copyMemory(Object source, long sourceOffset, Object destination, long destinationOffset,
      long bytes);

    byte getByte(Object base, long offset);

    short getShort(Object base, long offset);

    short getShort(long address);

    int getInt(Object base, long offset);

    int getInt(long address);

    long getLong(Object base, long offset);

    long getLong(long address);

    void putByte(Object base, long offset, byte value);

    void putByte(long address, byte value);

    void putShort(Object base, long offset, short value);

    void putShort(long address, short value);

    void putInt(Object base, long offset, int value);

    void putInt(long address, int value);

    void putLong(Object base, long offset, long value);

    void putLong(long address, long value);

    long allocateMemory(long bytes);

    void freeMemory(long address);
  }

  private static final class FakeUnsafe implements InvocationHandler {
    private static final long ADDRESS = 4096;
    private final Set<Method> calls = new HashSet<>();
    private final Set<Method> denied = new HashSet<>();
    private boolean zeroAddress;
    private int nativeAccesses;
    private int allocations;
    private int frees;
    private boolean allocated;

    boolean checkAvailable() {
      return HBasePlatformDependent.checkAvailable(UnsafeMethods.class, proxy());
    }

    Object proxy() {
      return Proxy.newProxyInstance(UnsafeMethods.class.getClassLoader(),
        new Class<?>[] { UnsafeMethods.class }, this);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
      calls.add(method);
      String name = method.getName();
      if (name.equals("freeMemory")) {
        frees++;
        assertTrue(allocated);
        assertEquals(ADDRESS, args[0]);
      }
      if (denied.contains(method)) {
        throw new UnsupportedOperationException(method.toString());
      }
      if (name.equals("arrayBaseOffset")) {
        return 0;
      }
      if (name.equals("allocateMemory")) {
        assertEquals((long) Long.BYTES, args[0]);
        if (zeroAddress) {
          return 0L;
        }
        allocations++;
        allocated = true;
        return ADDRESS;
      }
      if (name.equals("freeMemory")) {
        allocated = false;
        return null;
      }
      if (name.equals("copyMemory")) {
        assertEquals(0L, args[1]);
        assertEquals(0L, args[3]);
        assertTrue((Long) args[4] <= Array.getLength(args[0]));
        assertTrue((Long) args[4] <= Array.getLength(args[2]));
        return null;
      }

      boolean get = name.startsWith("get");
      boolean object = method.getParameterTypes()[0] == Object.class;
      Object base = object ? args[0] : null;
      long offset = (Long) args[object ? 1 : 0];
      if (base != null) {
        assertEquals(0, offset);
        assertTrue(Array.getLength(base) > 0);
      } else {
        nativeAccesses++;
        assertTrue(allocated);
        assertEquals(ADDRESS, offset);
      }
      return get ? zero(method.getReturnType()) : null;
    }

    private static Object zero(Class<?> type) {
      return Array.get(Array.newInstance(type, 1), 0);
    }
  }
}
