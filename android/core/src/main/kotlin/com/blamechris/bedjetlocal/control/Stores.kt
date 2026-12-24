package com.blamechris.bedjetlocal.control

/**
 * Which BedJet is ours. Every unit advertises the same name and service and nothing else
 * (RL-005), so ownership is recorded once, deliberately, by a person, and checked before every
 * connection. At most one address is held. Mirror of `device/registry.py`.
 */
interface OwnershipStore {
    fun registeredAddress(): String?

    fun register(address: String)

    fun forget()
}

/**
 * Which upstream-only commands this unit has been seen to obey (ADR-0008 decision 4.7).
 * Until one is recorded, its first send needs the owner to say they are at the bed.
 */
interface AttendedStore {
    fun isConfirmed(key: String): Boolean

    fun markConfirmed(key: String)
}

class InMemoryOwnershipStore(private var address: String? = null) : OwnershipStore {
    override fun registeredAddress(): String? = address

    override fun register(address: String) {
        this.address = address
    }

    override fun forget() {
        address = null
    }
}

class InMemoryAttendedStore(confirmed: Set<String> = emptySet()) : AttendedStore {
    private val keys = confirmed.toMutableSet()

    override fun isConfirmed(key: String): Boolean = key in keys

    override fun markConfirmed(key: String) {
        keys += key
    }
}
