// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.weave;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 由 {@link EomMixinBytecodeWeaver} 在 {@code postApply} 阶段写入已织入方法的字节码不可见标记注解（{@code invisibleAnnotations}），
 * 用于幂等防重复织入及离线字节码核验。
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface EomWovenMarker {
}
