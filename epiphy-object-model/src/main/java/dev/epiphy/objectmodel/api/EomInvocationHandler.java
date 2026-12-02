// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.objectmodel.api;

import java.util.function.Supplier;

/**
 * 受管对象模型单节点运行期调用句柄。
 */
@FunctionalInterface
public interface EomInvocationHandler {
    Object invoke(EomExecutionContext ctx, Supplier<Object> proceed);
}
