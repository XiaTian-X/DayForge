package com.dayforge.data.repository

class SyncRequiresAttentionException(message: String) : IllegalStateException(message)
class SyncProtocolException(message: String) : IllegalStateException(message)
class ServerIdentityMismatchException(message: String) : IllegalStateException(message)
class SyncEpochChangedException(message: String) : IllegalStateException(message)
