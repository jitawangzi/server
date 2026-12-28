package cn.game.util;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * 验证 {@link KryoUtils} 序列化精确长度（无尾部扩容零填充）、向后兼容旧节点尾部填充以及虚拟线程安全性。
 *
 * @author shuyongqiang
 */
class KryoUtilsTest {

	static class SamplePayload {
		int id;
		String name;

		SamplePayload() {
		}

		SamplePayload(int id, String name) {
			this.id = id;
			this.name = name;
		}
	}

	@Test
	void serializeReturnsExactBytesWithoutTrailingBufferPadding() {
		SamplePayload payload = new SamplePayload(42, "ok");

		byte[] raw = KryoUtils.serialize(payload);
		Assertions.assertTrue(raw.length > 0 && raw.length < 32,
				"serialize 不应返回初始容量 32 字节的未裁剪缓冲区，实际长度=" + raw.length);
		SamplePayload decoded = KryoUtils.deserialize(raw, SamplePayload.class);
		Assertions.assertEquals(42, decoded.id);
		Assertions.assertEquals("ok", decoded.name);

		byte[] withVersion = KryoUtils.serializeWithVersion(payload);
		Assertions.assertTrue(withVersion.length > 0 && withVersion.length < 32,
				"serializeWithVersion 不应返回未裁剪缓冲区，实际长度=" + withVersion.length);
		SamplePayload decodedVersioned = KryoUtils.deserializeWithVersion(withVersion, SamplePayload.class);
		Assertions.assertEquals(42, decodedVersioned.id);
		Assertions.assertEquals("ok", decodedVersioned.name);

		byte[] classAndObj = KryoUtils.serializeClassAndObject("hi");
		Assertions.assertTrue(classAndObj.length > 0 && classAndObj.length < 32,
				"serializeClassAndObject 不应返回未裁剪缓冲区，实际长度=" + classAndObj.length);
		Assertions.assertEquals("hi", KryoUtils.deserializeClassAndObject(classAndObj));

		byte[] classAndObjVer = KryoUtils.serializeClassAndObjectWithVersion("hi");
		Assertions.assertTrue(classAndObjVer.length > 0 && classAndObjVer.length < 32,
				"serializeClassAndObjectWithVersion 不应返回未裁剪缓冲区，实际长度=" + classAndObjVer.length);
		Assertions.assertEquals("hi", KryoUtils.deserializeClassAndObjectWithVersion(classAndObjVer));
	}

	@Test
	void deserializeRemainsCompatibleWithLegacyZeroPaddedBuffer() {
		byte[] exact = KryoUtils.serializeClassAndObject("legacy-compat");
		byte[] legacyPadded = Arrays.copyOf(exact, 64);
		Assertions.assertEquals("legacy-compat", KryoUtils.deserializeClassAndObject(legacyPadded));
	}

	@Test
	void virtualThreadRoundTripWorks() throws Exception {
		AtomicReference<Object> result = new AtomicReference<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread vt = Thread.ofVirtual().start(() -> {
			try {
				byte[] data = KryoUtils.serializeClassAndObject(new SamplePayload(7, "vt"));
				result.set(KryoUtils.deserializeClassAndObject(data));
			} catch (Throwable t) {
				failure.set(t);
			}
		});
		vt.join(5_000);
		Assertions.assertNull(failure.get());
		SamplePayload decoded = Assertions.assertInstanceOf(SamplePayload.class, result.get());
		Assertions.assertEquals(7, decoded.id);
		Assertions.assertEquals("vt", decoded.name);
	}
}
