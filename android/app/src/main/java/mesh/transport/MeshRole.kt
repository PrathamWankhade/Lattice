package mesh.transport

/**
 * Capability bits carried in a provisioning grant.
 *
 * These mirror `mesh_crypto::provision::role` on the Rust side. A grant names
 * exactly what the enrolled node is allowed to do inside the network.
 */
object MeshRole {
    /** May forward bundles for other nodes (a DTN relay). */
    const val RELAY = 1

    /** May persist bundles belonging to other nodes. */
    const val STORE = 1 shl 1

    /** May emit signed presence beacons. */
    const val ANNOUNCE = 1 shl 2

    /** May receive sealed direct messages. */
    const val DIRECT = 1 shl 3

    /** Everything a node could be allowed to do. */
    const val ALL = RELAY or STORE or ANNOUNCE or DIRECT
}
