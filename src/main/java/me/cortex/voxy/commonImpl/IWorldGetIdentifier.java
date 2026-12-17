package me.cortex.voxy.commonImpl;

public interface IWorldGetIdentifier {
    WorldIdentifier voxy$getIdentifier();

    //Replaces the identifier with one that has the given biome seed. Does nothing if the level has no identifier
    void voxy$setBiomeSeed(long biomeSeed);
}
