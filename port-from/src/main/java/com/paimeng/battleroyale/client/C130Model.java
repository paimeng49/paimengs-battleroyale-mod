package com.paimeng.battleroyale.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.paimeng.battleroyale.BattleRoyaleMod;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.resources.ResourceLocation;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * [BR-C130] C-130 运行时模型：按骨骼分组的带逐面 UV 四边形（quad）。
 *
 * <p>来源是用户提供的 Blockbench 模型（269 个立方体 / 1614 个面，逐面 UV 排在
 * 64x64 贴图上），由 {@code tools/bake_c130.py} 在构建前烘焙成
 * {@code assets/battleroyale/entity_models/c130.json}：顶点已换算成方块单位、
 * 按整体包围盒中心对中、整体放大 3 倍，并按骨骼（Body / Wings / Tail /
 * Propeller_1..4）分组、记下每组的旋转原点（pivot）。
 *
 * <p><b>不吃 GeckoLib 依赖</b>：本模组刻意不引入额外前置模组，飞机也不是实体
 * （挂在 {@code WorldRenderEvents} 上画），GeckoLib 的 {@code GeoModel} 需要
 * 一个 {@code Animatable} 实例来驱动，为此造个假实体反而更绕。真正需要的只有
 * 「每帧把螺旋桨绕自己的轴心转一个角度」，用原版公开的
 * {@link VertexConsumer#vertex(Matrix4f, float, float, float)} 逐部件换矩阵即可，
 * 模型格式与原版实体渲染同一条管线、同一张 {@code entityCutout} 图层。
 *
 * <p>螺旋桨的旋转是纯客户端视觉效果，没有任何网络包：角度由渲染时刻直接算出来。
 */
@Environment(EnvType.CLIENT)
public final class C130Model {
    /** 实体贴图（从 bbmodel 内嵌数据提取）。 */
    public static final ResourceLocation TEXTURE =
            new ResourceLocation(BattleRoyaleMod.MOD_ID, "textures/entity/c130.png");

    private static final String RESOURCE =
            "assets/" + BattleRoyaleMod.MOD_ID + "/entity_models/c130.json";

    private static final int FLOATS_PER_QUAD_P = 12; // 4 顶点 x y z
    private static final int FLOATS_PER_QUAD_U = 8;  // 4 顶点 u v
    private static final int FLOATS_PER_QUAD_N = 3;  // 面法线

    /** 螺旋桨骨骼命名前缀（模型里是 Propeller_1 .. Propeller_4）。 */
    private static final String PROPELLER_PREFIX = "Propeller_";
    /** 四副螺旋桨的相位错开一点，避免四片桨叶同拍闪烁（弧度）。 */
    private static final float PROPELLER_PHASE_STEP = 0.19F;

    /** 一组同骨骼的四边形 + 它的旋转轴心（方块单位，相对模型中心）。 */
    private static final class Part {
        final String name;
        final float[] pivot;
        /** >=0 表示这是螺旋桨，数值是它在四个螺旋桨里的序号；-1 表示静态部件。 */
        final int propellerIndex;
        final float[] pos;
        final float[] uv;
        final float[] normal;
        final int quadCount;

        Part(String name, float[] pivot, int propellerIndex,
             float[] pos, float[] uv, float[] normal, int quadCount) {
            this.name = name;
            this.pivot = pivot;
            this.propellerIndex = propellerIndex;
            this.pos = pos;
            this.uv = uv;
            this.normal = normal;
            this.quadCount = quadCount;
        }

        boolean isPropeller() {
            return propellerIndex >= 0;
        }
    }

    private final Part[] parts;

    // 每帧复用，避免每帧给四个螺旋桨各 new 两个矩阵（渲染线程独占，无并发问题）
    private final Matrix4f scratchModel = new Matrix4f();
    private final Matrix3f scratchNormal = new Matrix3f();
    private final Matrix3f scratchRotation = new Matrix3f();

    private static volatile C130Model instance;

    private C130Model(Part[] parts) {
        this.parts = parts;
    }

    public static C130Model get() {
        C130Model local = instance;
        if (local == null) {
            synchronized (C130Model.class) {
                local = instance;
                if (local == null) {
                    local = load();
                    instance = local;
                }
            }
        }
        return local;
    }

    public boolean isEmpty() {
        return parts.length == 0;
    }

    /**
     * 把所有四边形画进 vertex consumer（模型坐标已是方块单位）。
     *
     * @param propellerAngle 螺旋桨当前旋转角（弧度，绕模型 Z 轴；机头朝 -Z，
     *                       所以螺旋桨盘面正好落在 XY 平面里转）
     */
    public void draw(Matrix4f modelMatrix, Matrix3f normalMatrix, VertexConsumer consumer,
                     int light, int overlay, float propellerAngle) {
        for (Part part : parts) {
            Matrix4f model = modelMatrix;
            Matrix3f normals = normalMatrix;
            if (part.isPropeller()) {
                float angle = propellerAngle + part.propellerIndex * PROPELLER_PHASE_STEP;
                float px = part.pivot[0];
                float py = part.pivot[1];
                float pz = part.pivot[2];
                // T(pivot) * Rz(angle) * T(-pivot)：绕自己的轴心转，位置不动
                scratchModel.set(modelMatrix)
                        .translate(px, py, pz)
                        .rotateZ(angle)
                        .translate(-px, -py, -pz);
                scratchRotation.rotationZ(angle);
                scratchNormal.set(normalMatrix).mul(scratchRotation);
                model = scratchModel;
                normals = scratchNormal;
            }
            for (int q = 0; q < part.quadCount; q++) {
                int pBase = q * FLOATS_PER_QUAD_P;
                int uBase = q * FLOATS_PER_QUAD_U;
                int nBase = q * FLOATS_PER_QUAD_N;
                float nx = part.normal[nBase];
                float ny = part.normal[nBase + 1];
                float nz = part.normal[nBase + 2];
                for (int v = 0; v < 4; v++) {
                    int pi = pBase + v * 3;
                    int ui = uBase + v * 2;
                    consumer.vertex(model, part.pos[pi], part.pos[pi + 1], part.pos[pi + 2])
                            .color(255, 255, 255, 255)
                            .uv(part.uv[ui], part.uv[ui + 1])
                            .overlayCoords(overlay)
                            .uv2(light)
                            .normal(normals, nx, ny, nz)
                            .endVertex();
                }
            }
        }
    }

    private static C130Model load() {
        try {
            Optional<ModContainer> container =
                    FabricLoader.getInstance().getModContainer(BattleRoyaleMod.MOD_ID);
            Optional<Path> found = container.isPresent() ? container.get().findPath(RESOURCE)
                    : Optional.empty();
            if (found.isEmpty()) {
                BattleRoyaleMod.LOGGER.warn("[BR-C130] 找不到烘焙模型资源 {}，飞机将不可见", RESOURCE);
                return new C130Model(new Part[0]);
            }
            JsonObject root;
            try (var reader = Files.newBufferedReader(found.get())) {
                root = new JsonParser().parse(reader).getAsJsonObject();
            }
            JsonArray partArray = root.getAsJsonArray("parts");
            Part[] loaded = new Part[partArray.size()];
            int propellerCount = 0;
            int totalQuads = 0;
            for (int i = 0; i < partArray.size(); i++) {
                JsonObject partJson = partArray.get(i).getAsJsonObject();
                String name = partJson.get("name").getAsString();
                boolean propeller = name.startsWith(PROPELLER_PREFIX);
                float[] pivot = new float[3];
                fill(partJson.getAsJsonArray("pivot"), pivot, 0);
                JsonArray quads = partJson.getAsJsonArray("quads");
                int n = quads.size();
                float[] pos = new float[n * FLOATS_PER_QUAD_P];
                float[] uv = new float[n * FLOATS_PER_QUAD_U];
                float[] normal = new float[n * FLOATS_PER_QUAD_N];
                for (int q = 0; q < n; q++) {
                    JsonObject quad = quads.get(q).getAsJsonObject();
                    fill(quad.getAsJsonArray("p"), pos, q * FLOATS_PER_QUAD_P);
                    fill(quad.getAsJsonArray("u"), uv, q * FLOATS_PER_QUAD_U);
                    fill(quad.getAsJsonArray("n"), normal, q * FLOATS_PER_QUAD_N);
                }
                loaded[i] = new Part(name, pivot, propeller ? propellerCount++ : -1,
                        pos, uv, normal, n);
                totalQuads += n;
            }
            BattleRoyaleMod.LOGGER.info("[BR-C130] C-130 模型加载完成：{} 组骨骼、{} 个螺旋桨、{} 个四边形",
                    loaded.length, propellerCount, totalQuads);
            return new C130Model(loaded);
        } catch (Throwable t) {
            BattleRoyaleMod.LOGGER.warn("[BR-C130] 加载 C-130 模型失败，飞机将不可见", t);
            return new C130Model(new Part[0]);
        }
    }

    private static void fill(JsonArray src, float[] dst, int offset) {
        for (int i = 0; i < src.size(); i++) {
            dst[offset + i] = src.get(i).getAsFloat();
        }
    }
}
