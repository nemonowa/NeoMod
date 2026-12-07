package neo.interpolation;

import net.minecraft.core.PositionAndRotation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InterpolationHandler;
import net.minecraft.world.entity.InterpolationTracker;
import net.minecraft.world.entity.LinearInterpolationHandler;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;

public final class SwitchableInterpolationHandler
        implements InterpolationHandler {

    private final Entity entity;
    private final InterpolationHandler vanilla;
    /** 旧版の補間。CLASSIC を初めて使う時に作る (既定の VANILLA の間は作らない。P-42)。 */
    private InterpolationHandler classic;

    private InterpolationMode mode;

    public SwitchableInterpolationHandler(
            Entity entity,
            InterpolationHandler vanilla,
            InterpolationMode mode
    ) {
        this.entity = entity;
        this.vanilla = vanilla;
        this.mode = mode;
    }

    private InterpolationHandler getActive() {
        return switch (mode) {
            case VANILLA -> vanilla;
            case CLASSIC -> {
                if (classic == null) {
                    classic = LinearInterpolationHandler.create(entity, 3);
                }
                yield classic;
            }
        };
    }

    public void setInterpolationMode(
            InterpolationMode newMode
    ) {
        if (this.mode == newMode) {
            return;
        }

        InterpolationHandler active = getActive();

        PositionAndRotation target = active.target();

        active.cancel();

        this.mode = newMode;

        if (target != null) {
            getActive().interpolateTo(
                PositionPath.of(target.position()),
                target.yRot(),
                target.xRot(),
                true
            );
        }
    }

    @Override
    public InterpolationTracker interpolationTracker() {
        return getActive().interpolationTracker();
    }

    @Override
    public PositionAndRotation target() {
        return getActive().target();
    }

    @Override
    public boolean interpolateTo(
            PositionPath position,
            float yRot,
            float xRot,
            boolean hasRotation
    ) {
        return getActive().interpolateTo(
            position,
            yRot,
            xRot,
            hasRotation
        );
    }

    @Override
    public void interpolate() {
        getActive().interpolate();
    }

    @Override
    public void applyPredictedMovement(Vec3 delta) {
        getActive().applyPredictedMovement(delta);
    }

    @Override
    public boolean hasActiveInterpolation() {
        return getActive().hasActiveInterpolation();
    }

    @Override
    public void cancel() {
        getActive().cancel();
    }
        }
