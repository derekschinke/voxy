package me.cortex.voxy.commonImpl;

public interface IWorldGetIdentifier {
    WorldIdentifier voxy$getIdentifier();

    //Replaces the identifier with one that has the given biome seed. Does nothing if the level has no identifier
    default void voxy$setBiomeSeed(long biomeSeed) {
        // Legacy providers can be read-only. The Level mixin overrides this method.
        if (voxy$getIdentifier() != null) {
            throw new UnsupportedOperationException("This world identifier is read-only");
        }
    }
}
