---- MODULE InjectorJitBindingData ----
(*
 * Formal TLA+ specification of Guice's lock-free published JIT binding cache
 * and root-monitor staged publication protocol in InjectorJitBindingData and
 * InjectorImpl.
 *
 * Models:
 *   - Per-injector lazily allocated ConcurrentHashMap (publishedJitBindings)
 *     for lock-free lookups, plus parent-chain lookup precedence and
 *     options.jitDisabled / JitLimitation (EXISTING_JIT, NO_JIT, EXISTING_ONLY).
 *   - Root-monitor (jitBindingData.lock()) guarded staging state:
 *     jitCreationDepth, dirtyStaged, and per-injector stagedJitBindings.
 *   - Recursive JIT creation (ConstructorBindingImpl DelayedInitialize),
 *     circular dependency resolution against stagedJitBindings, and
 *     key.withoutAttributes() alias fallback to an explicit base binding.
 *   - Failure rollback via removeFailedJitBinding and cleanup, including
 *     constructors.isLoading(ip) removal deferral while a constructor is
 *     still loading on the call stack.
 *   - Outermost endJitCreation() flushing dirtyStaged injector-by-injector
 *     and entry-by-entry (partial putAll visibility in ConcurrentHashMap)
 *     while concurrent lock-free readers execute without holding lock().
 *)

EXTENDS Integers, Sequences, FiniteSets, TLC

CONSTANTS
    Threads,        \* Symmetric set of worker threads
    RootInjector,   \* Root injector identifier
    ChildInjector,  \* Child injector identifier (may equal RootInjector)
    K1, K2,         \* Unannotated JIT-creatable constructor keys
    KAlias,         \* Annotated key with attributes; aliases KBase
    KBase,          \* Annotated base key without attributes (explicitly bound)
    MaxDepth        \* Maximum recursive JIT creation depth

ASSUME Threads /= {}
ASSUME MaxDepth \in Nat /\ MaxDepth >= 2
ASSUME K1 /= K2
ASSUME KAlias /= K1 /\ KAlias /= K2
ASSUME KBase \notin {K1, K2, KAlias}
ASSUME RootInjector /= "None" /\ ChildInjector /= "None"

Injectors == {RootInjector, ChildInjector}
JitKeys == {K1, K2}
LookupKeys == {K1, K2, KAlias}
Keys == {K1, K2, KAlias, KBase}
Modes == {"EXISTING_JIT", "NO_JIT", "EXISTING_ONLY"}

VARIABLES
    publishedAllocated,   \* [Injectors -> BOOLEAN]: lazy CHM allocation
    publishedJitBindings, \* [Injectors -> [Keys -> BindingRecord]]
    stagedAllocated,      \* [Injectors -> BOOLEAN]: lazy staged HashMap alloc
    stagedJitBindings,    \* [Injectors -> [Keys -> BindingRecord]]
    dirtyStaged,          \* Seq(Injectors): injectors with allocated staged map
    jitCreationDepth,     \* 0..MaxDepth: active creation nesting on root
    failedJitBindings,    \* [Injectors -> SUBSET Keys]
    bannedKeys,           \* [Injectors -> SUBSET Keys]
    isLoading,            \* [Injectors -> [JitKeys -> BOOLEAN]]
    jitDisabled,          \* [Injectors -> BOOLEAN]
    lockHolder,           \* Threads \cup {"None"}
    inFlight,             \* SUBSET (Injectors \X Keys) put while depth > 0
    surviving,            \* SUBSET (Injectors \X Keys) initialized & unrolled-back
    pc,                   \* [Threads -> PCStates]
    req,                  \* [Threads -> RequestRecord]
    curInj,               \* [Threads -> Injectors \cup {"None"}]
    observed,             \* [Threads -> ObservedRecord]
    stack,                \* [Threads -> Seq(FrameRecord)]
    flushOrder,           \* [Threads -> Seq(Injectors)]
    flushingInj,          \* [Threads -> Injectors \cup {"None"}]
    flushingMap           \* [Threads -> [Keys -> BindingRecord]]

sharedVars == <<publishedAllocated, publishedJitBindings,
                stagedAllocated, stagedJitBindings, dirtyStaged,
                jitCreationDepth, failedJitBindings, bannedKeys, isLoading,
                jitDisabled, lockHolder, inFlight, surviving>>

threadVars == <<pc, req, curInj, observed, stack,
                flushOrder, flushingInj, flushingMap>>

vars == <<sharedVars, threadVars>>

Symmetry == Permutations(Threads) \cup Permutations(JitKeys)

-----------------------------------------------------------------------------
(* Types and stateless helper operators *)

BindingRecord == [
    present     : BOOLEAN,
    initialized : BOOLEAN,
    deps        : SUBSET Keys,
    isAlias     : BOOLEAN
]

NullBinding == [
    present     |-> FALSE,
    initialized |-> FALSE,
    deps        |-> {},
    isAlias     |-> FALSE
]

EmptyKeyMap == [k \in Keys |-> NullBinding]

RequestRecord == [
    active : BOOLEAN,
    inj    : Injectors,
    key    : Keys,
    mode   : Modes
]

NullReq == [
    active |-> FALSE,
    inj    |-> RootInjector,
    key    |-> KBase,
    mode   |-> "EXISTING_JIT"
]

FrameRecord == [
    reqInj : Injectors,
    tryInj : Injectors,
    key    : Keys,
    phase  : {"try_create", "initializing"},
    deps   : SUBSET Keys,
    failed : BOOLEAN
]

ObservedRecord == [
    kind           : {"None", "NotFound", "Disallowed", "Explicit", "Jit"},
    inj            : Injectors,
    key            : Keys,
    initialized    : BOOLEAN,
    inFlightAtRead : BOOLEAN,
    depsOkAtRead   : BOOLEAN,
    shadowedAtRead : BOOLEAN
]

NullObserved == [
    kind           |-> "None",
    inj            |-> RootInjector,
    key            |-> KBase,
    initialized    |-> FALSE,
    inFlightAtRead |-> FALSE,
    depsOkAtRead   |-> FALSE,
    shadowedAtRead |-> FALSE
]

PCStates == {"idle", "lf_scan", "lf_done", "wait_lock", "locked_done",
             "creating", "flushing"}

LOCAL ParentOf(inj) ==
    IF inj = RootInjector THEN "None" ELSE RootInjector

\* Model KBase as explicitly bound on RootInjector (inherited by ChildInjector
\* via InjectorBindingData.getExplicitBinding).
LOCAL ExplicitBindings(inj) ==
    IF inj = RootInjector THEN {KBase} ELSE {}

LOCAL HasExplicit(inj, k) ==
    \/ k \in ExplicitBindings(inj)
    \/ (ParentOf(inj) /= "None" /\ k \in ExplicitBindings(ParentOf(inj)))

LOCAL ExplicitOwner(inj, k) ==
    IF k \in ExplicitBindings(inj) THEN inj ELSE ParentOf(inj)

LOCAL MapKeys(m) == {k \in Keys : m[k].present}

LOCAL PublishedKeys(inj) ==
    IF publishedAllocated[inj] THEN MapKeys(publishedJitBindings[inj]) ELSE {}

LOCAL StagedKeys(inj) ==
    IF stagedAllocated[inj] THEN MapKeys(stagedJitBindings[inj]) ELSE {}

\* Lookup in InjectorJitBindingData.getJitBinding(key): staged before published.
LOCAL HasLocalJit(inj, k) ==
    k \in StagedKeys(inj) \/ k \in PublishedKeys(inj)

LOCAL GetLocalJit(inj, k) ==
    IF k \in StagedKeys(inj)
    THEN stagedJitBindings[inj][k]
    ELSE IF k \in PublishedKeys(inj)
         THEN publishedJitBindings[inj][k]
         ELSE NullBinding

LOCAL HasJitInChain(inj, k) ==
    \/ HasLocalJit(inj, k)
    \/ (ParentOf(inj) /= "None" /\ HasLocalJit(ParentOf(inj), k))

LOCAL JitOwnerInChain(inj, k) ==
    IF HasLocalJit(inj, k) THEN inj ELSE ParentOf(inj)

LOCAL HasPublishedInChain(inj, k) ==
    \/ k \in PublishedKeys(inj)
    \/ (ParentOf(inj) /= "None" /\ k \in PublishedKeys(ParentOf(inj)))

\* Mirrors InjectorImpl.isJitDisallowedForExistingBinding.
\* K1, K2, and KAlias are non-exempt constructor/alias bindings.
LOCAL IsJitDisallowed(inj, mode) ==
    jitDisabled[inj] /\ mode = "NO_JIT"

LOCAL ModesFor(inj) ==
    IF jitDisabled[inj] THEN Modes ELSE {"EXISTING_JIT", "EXISTING_ONLY"}

\* Mirrors InjectorJitBindingData.recordDirtyStaged uniqueness invariant.
LOCAL NoDuplicateSeq(s) ==
    \A i, j \in 1..Len(s) : i /= j => s[i] /= s[j]

\* Any surviving binding awaiting flush in the active flushing thread.
LOCAL IsPendingFlush(inj, k) ==
    \E t \in Threads :
        pc[t] = "flushing" /\
        ( \/ (flushingInj[t] = inj /\ flushingMap[t][k].present)
          \/ (\E idx \in 1..Len(flushOrder[t]) :
                  flushOrder[t][idx] = inj /\ k \in StagedKeys(inj)) )

\* A dependency d of a binding on inj is satisfied if explicit or present in
\* inj's chain (published or awaiting flush in staged/flushingMap).
LOCAL DepSatisfied(inj, d) ==
    \/ HasExplicit(inj, d)
    \/ HasPublishedInChain(inj, d)
    \/ IsPendingFlush(inj, d)
    \/ (ParentOf(inj) /= "None" /\ IsPendingFlush(ParentOf(inj), d))

\* Cleanup closure on inj after removing rootKey (mirrors InjectorImpl.cleanup
\* and removeFailedJitBinding with constructors.isLoading deferral).
LOCAL CleanupStep(inj, jitMap, reach, failed) ==
    failed \cup {
        k \in reach :
            /\ jitMap[k].present
            /\ \/ ~jitMap[k].initialized
               \/ \E d \in jitMap[k].deps :
                      ~HasExplicit(inj, d) /\ (~jitMap[d].present \/ d \in failed)
    }

LOCAL ReachStep(jitMap, S) ==
    S \cup UNION {IF jitMap[k].present THEN jitMap[k].deps ELSE {} : k \in S}

LOCAL CleanupOutcome(inj, rootKey, rootDeps) ==
    LET baseMap == [k \in Keys |->
                      IF k = rootKey THEN NullBinding ELSE GetLocalJit(inj, k)]
        r1 == ReachStep(baseMap, rootDeps)
        r2 == ReachStep(baseMap, r1)
        r3 == ReachStep(baseMap, r2)
        reach == ReachStep(baseMap, r3)
        f1 == CleanupStep(inj, baseMap, reach, {})
        f2 == CleanupStep(inj, baseMap, reach, f1)
        f3 == CleanupStep(inj, baseMap, reach, f2)
        failSet == CleanupStep(inj, baseMap, reach, f3)
        removed == {rootKey} \cup {
            k \in failSet : ~(k \in JitKeys /\ isLoading[inj][k])
        }
    IN [failedAdds |-> {rootKey} \cup failSet, removed |-> removed]

LOCAL RemoveKeysFromMap(mapVal, remSet) ==
    [k \in Keys |-> IF k \in remSet THEN NullBinding ELSE mapVal[k]]

LOCAL StagePut(inj, k, binding) ==
    IF ~stagedAllocated[inj]
    THEN [
        alloc  |-> [stagedAllocated EXCEPT ![inj] = TRUE],
        staged |-> [stagedJitBindings EXCEPT
                        ![inj] = [EmptyKeyMap EXCEPT ![k] = binding]],
        dirty  |-> Append(dirtyStaged, inj)
    ]
    ELSE [
        alloc  |-> stagedAllocated,
        staged |-> [stagedJitBindings EXCEPT ![inj][k] = binding],
        dirty  |-> dirtyStaged
    ]

TypeOK ==
    /\ publishedAllocated \in [Injectors -> BOOLEAN]
    /\ publishedJitBindings \in [Injectors -> [Keys -> BindingRecord]]
    /\ stagedAllocated \in [Injectors -> BOOLEAN]
    /\ stagedJitBindings \in [Injectors -> [Keys -> BindingRecord]]
    /\ dirtyStaged \in Seq(Injectors)
    /\ Len(dirtyStaged) <= Cardinality(Injectors)
    /\ NoDuplicateSeq(dirtyStaged)
    /\ jitCreationDepth \in 0..MaxDepth
    /\ failedJitBindings \in [Injectors -> SUBSET Keys]
    /\ bannedKeys \in [Injectors -> SUBSET Keys]
    /\ isLoading \in [Injectors -> [JitKeys -> BOOLEAN]]
    /\ jitDisabled \in [Injectors -> BOOLEAN]
    /\ lockHolder \in Threads \cup {"None"}
    /\ inFlight \subseteq (Injectors \X Keys)
    /\ surviving \subseteq (Injectors \X Keys)
    /\ pc \in [Threads -> PCStates]
    /\ req \in [Threads -> RequestRecord]
    /\ curInj \in [Threads -> Injectors \cup {"None"}]
    /\ observed \in [Threads -> ObservedRecord]
    /\ \A t \in Threads :
           /\ Len(stack[t]) <= MaxDepth
           /\ \A i \in 1..Len(stack[t]) : stack[t][i] \in FrameRecord
           /\ Len(flushOrder[t]) <= Cardinality(Injectors)
           /\ NoDuplicateSeq(flushOrder[t])
    /\ flushingInj \in [Threads -> Injectors \cup {"None"}]
    /\ flushingMap \in [Threads -> [Keys -> BindingRecord]]

-----------------------------------------------------------------------------
(* Initial state and state machine transitions *)

Init ==
    /\ publishedAllocated = [inj \in Injectors |-> FALSE]
    /\ publishedJitBindings = [inj \in Injectors |-> EmptyKeyMap]
    /\ stagedAllocated = [inj \in Injectors |-> FALSE]
    /\ stagedJitBindings = [inj \in Injectors |-> EmptyKeyMap]
    /\ dirtyStaged = <<>>
    /\ jitCreationDepth = 0
    /\ failedJitBindings = [inj \in Injectors |-> {}]
    /\ bannedKeys = [inj \in Injectors |-> {}]
    /\ isLoading = [inj \in Injectors |-> [k \in JitKeys |-> FALSE]]
    /\ \E childDisabled \in BOOLEAN :
           jitDisabled = [inj \in Injectors |->
               IF inj = RootInjector THEN FALSE ELSE childDisabled]
    /\ lockHolder = "None"
    /\ inFlight = {}
    /\ surviving = {}
    /\ pc = [t \in Threads |-> "idle"]
    /\ req = [t \in Threads |-> NullReq]
    /\ curInj = [t \in Threads |-> "None"]
    /\ observed = [t \in Threads |-> NullObserved]
    /\ stack = [t \in Threads |-> <<>>]
    /\ flushOrder = [t \in Threads |-> <<>>]
    /\ flushingInj = [t \in Threads |-> "None"]
    /\ flushingMap = [t \in Threads |-> EmptyKeyMap]

\* Reset a thread back to canonical idle state so completed threads do not
\* pollute fingerprints.
LOCAL ReturnToIdle(t) ==
    /\ pc' = [pc EXCEPT ![t] = "idle"]
    /\ req' = [req EXCEPT ![t] = NullReq]
    /\ curInj' = [curInj EXCEPT ![t] = "None"]
    /\ observed' = [observed EXCEPT ![t] = NullObserved]
    /\ stack' = [stack EXCEPT ![t] = <<>>]
    /\ flushOrder' = [flushOrder EXCEPT ![t] = <<>>]
    /\ flushingInj' = [flushingInj EXCEPT ![t] = "None"]
    /\ flushingMap' = [flushingMap EXCEPT ![t] = EmptyKeyMap]

\* 1. Start a lookup (getBinding, getExistingBinding, or getProvider) on inj.
StartLookup(t) ==
    /\ pc[t] = "idle"
    /\ \E inj \in Injectors :
       \E k \in LookupKeys, m \in ModesFor(inj) :
           LET newReq == [active |-> TRUE, inj |-> inj, key |-> k, mode |-> m] IN
           IF HasExplicit(inj, k)
           THEN \* Fast path: explicit binding hit without lock or JIT lookup.
                /\ pc' = [pc EXCEPT ![t] = "lf_done"]
                /\ req' = [req EXCEPT ![t] = newReq]
                /\ curInj' = [curInj EXCEPT ![t] = "None"]
                /\ observed' = [observed EXCEPT ![t] = [
                       kind           |-> "Explicit",
                       inj            |-> ExplicitOwner(inj, k),
                       key            |-> k,
                       initialized    |-> TRUE,
                       inFlightAtRead |-> FALSE,
                       depsOkAtRead   |-> TRUE,
                       shadowedAtRead |-> FALSE
                   ]]
                /\ UNCHANGED <<stack, flushOrder, flushingInj, flushingMap>>
           ELSE \* Enter lock-free findPublishedJitBinding(k) walk.
                /\ pc' = [pc EXCEPT ![t] = "lf_scan"]
                /\ req' = [req EXCEPT ![t] = newReq]
                /\ curInj' = [curInj EXCEPT ![t] = inj]
                /\ UNCHANGED <<observed, stack, flushOrder, flushingInj, flushingMap>>
    /\ UNCHANGED sharedVars

\* 2. Lock-free step inside findPublishedJitBinding(k): read volatile
\*    publishedJitBindings[curInj[t]] without holding jitBindingData.lock().
LockFreeScanStep(t) ==
    /\ pc[t] = "lf_scan"
    /\ LET ci == curInj[t]
           r  == req[t]
           p  == ParentOf(ci)
       IN IF r.key \in PublishedKeys(ci)
          THEN LET b == publishedJitBindings[ci][r.key]
                   shadowed ==
                       /\ ci /= r.inj
                       /\ (HasExplicit(r.inj, r.key) \/ HasLocalJit(r.inj, r.key))
                   obs == IF IsJitDisallowed(r.inj, r.mode)
                          THEN [NullObserved EXCEPT !.kind = "Disallowed"]
                          ELSE [
                              kind           |-> "Jit",
                              inj            |-> ci,
                              key            |-> r.key,
                              initialized    |-> b.initialized,
                              inFlightAtRead |-> (<<ci, r.key>> \in inFlight),
                              depsOkAtRead   |-> (\A d \in b.deps : DepSatisfied(ci, d)),
                              shadowedAtRead |-> shadowed
                          ]
               IN /\ pc' = [pc EXCEPT ![t] = "lf_done"]
                  /\ curInj' = [curInj EXCEPT ![t] = "None"]
                  /\ observed' = [observed EXCEPT ![t] = obs]
                  /\ UNCHANGED <<req, stack, flushOrder, flushingInj, flushingMap>>
          ELSE IF p /= "None"
               THEN /\ curInj' = [curInj EXCEPT ![t] = p]
                    /\ UNCHANGED <<pc, req, observed, stack,
                                   flushOrder, flushingInj, flushingMap>>
               ELSE \* Lock-free miss: fall back to synchronized (lock()).
                    /\ pc' = [pc EXCEPT ![t] = "wait_lock"]
                    /\ curInj' = [curInj EXCEPT ![t] = "None"]
                    /\ UNCHANGED <<req, observed, stack,
                                   flushOrder, flushingInj, flushingMap>>
    /\ UNCHANGED sharedVars

\* Finish a lock-free read after invariants observe observed[t].
FinishLockFreeRead(t) ==
    /\ pc[t] = "lf_done"
    /\ ReturnToIdle(t)
    /\ UNCHANGED sharedVars

\* 3. Fallback on lock-free miss: acquire root monitor and check getJitBinding.
AcquireLockAndCheck(t) ==
    /\ pc[t] = "wait_lock"
    /\ lockHolder = "None"
    /\ LET r == req[t]
       IN IF HasJitInChain(r.inj, r.key)
          THEN LET owner == JitOwnerInChain(r.inj, r.key)
                   b     == GetLocalJit(owner, r.key)
                   obs   == IF IsJitDisallowed(r.inj, r.mode)
                            THEN [NullObserved EXCEPT !.kind = "Disallowed"]
                            ELSE [
                                kind           |-> "Jit",
                                inj            |-> owner,
                                key            |-> r.key,
                                initialized    |-> b.initialized,
                                inFlightAtRead |-> (<<owner, r.key>> \in inFlight),
                                depsOkAtRead   |-> (\A d \in b.deps : DepSatisfied(owner, d)),
                                shadowedAtRead |-> FALSE
                            ]
               IN /\ lockHolder' = t
                  /\ pc' = [pc EXCEPT ![t] = "locked_done"]
                  /\ observed' = [observed EXCEPT ![t] = obs]
                  /\ UNCHANGED <<publishedAllocated, publishedJitBindings,
                                 stagedAllocated, stagedJitBindings,
                                 dirtyStaged, jitCreationDepth,
                                 failedJitBindings, bannedKeys, isLoading,
                                 jitDisabled, inFlight, surviving, req, curInj,
                                 stack, flushOrder, flushingInj, flushingMap>>
          ELSE IF r.mode = "EXISTING_ONLY" \/ jitDisabled[r.inj]
               THEN LET obsKind == IF r.mode = "EXISTING_ONLY"
                                   THEN "NotFound"
                                   ELSE "Disallowed"
                    IN /\ lockHolder' = t
                       /\ pc' = [pc EXCEPT ![t] = "locked_done"]
                       /\ observed' = [observed EXCEPT ![t].kind = obsKind]
                       /\ UNCHANGED <<publishedAllocated, publishedJitBindings,
                                      stagedAllocated, stagedJitBindings,
                                      dirtyStaged, jitCreationDepth,
                                      failedJitBindings, bannedKeys, isLoading,
                                      jitDisabled, inFlight, surviving, req,
                                      curInj, stack, flushOrder, flushingInj,
                                      flushingMap>>
               ELSE \* Enter beginJitCreation() and push root creation frame.
                    LET firstTry == IF ParentOf(r.inj) /= "None"
                                    THEN ParentOf(r.inj)
                                    ELSE r.inj
                        frame == [
                            reqInj  |-> r.inj,
                            tryInj  |-> firstTry,
                            key     |-> r.key,
                            phase   |-> "try_create",
                            deps    |-> {},
                            failed  |-> FALSE
                        ]
                    IN /\ lockHolder' = t
                       /\ jitCreationDepth' = jitCreationDepth + 1
                       /\ pc' = [pc EXCEPT ![t] = "creating"]
                       /\ req' = [req EXCEPT ![t] = NullReq]
                       /\ stack' = [stack EXCEPT ![t] = <<frame>>]
                       /\ UNCHANGED <<publishedAllocated, publishedJitBindings,
                                      stagedAllocated, stagedJitBindings,
                                      dirtyStaged, failedJitBindings,
                                      bannedKeys, isLoading, jitDisabled,
                                      inFlight, surviving, curInj,
                                      observed, flushOrder, flushingInj,
                                      flushingMap>>

\* Release lock after locked_done observation.
ReleaseLockAndFinish(t) ==
    /\ pc[t] = "locked_done"
    /\ lockHolder = t
    /\ lockHolder' = "None"
    /\ ReturnToIdle(t)
    /\ UNCHANGED <<publishedAllocated, publishedJitBindings,
                   stagedAllocated, stagedJitBindings, dirtyStaged,
                   jitCreationDepth, failedJitBindings, bannedKeys, isLoading,
                   jitDisabled, inFlight, surviving>>

\* Helper for exiting the top creation frame (models endJitCreation() and
\* parent-frame return).
LOCAL ExitTopFrame(t, succeeded) ==
    LET stk == stack[t]
        newDepth == jitCreationDepth - 1
    IN /\ jitCreationDepth' = newDepth
       /\ IF newDepth = 0
          THEN \* Outermost endJitCreation(): hand dirtyStaged to flush loop.
               /\ pc' = [pc EXCEPT ![t] = "flushing"]
               /\ req' = [req EXCEPT ![t] = NullReq]
               /\ stack' = [stack EXCEPT ![t] = <<>>]
               /\ flushOrder' = [flushOrder EXCEPT ![t] = dirtyStaged]
               /\ dirtyStaged' = <<>>
               /\ inFlight' = {}
               /\ UNCHANGED <<curInj, observed, flushingInj, flushingMap>>
          ELSE \* Return to parent frame; propagate failure into parent Errors.
               LET popped == SubSeq(stk, 1, Len(stk) - 1)
                   pTop   == popped[Len(popped)]
                   updTop == [pTop EXCEPT !.failed = @ \/ ~succeeded]
               IN /\ stack' = [stack EXCEPT ![t] =
                                   [popped EXCEPT ![Len(popped)] = updTop]]
                  /\ UNCHANGED <<pc, dirtyStaged, inFlight, req, curInj,
                                 observed, flushOrder, flushingInj, flushingMap>>

\* 4. Attempt createJustInTimeBinding(key) on frame.tryInj.
CreateFrameTry(t) ==
    /\ pc[t] = "creating"
    /\ lockHolder = t
    /\ stack[t] /= <<>>
    /\ LET stk == stack[t]
           idx == Len(stk)
           f   == stk[idx]
           ti  == f.tryInj
           ri  == f.reqInj
           k   == f.key
       IN /\ f.phase = "try_create"
          /\ IF k \in bannedKeys[ti]
             THEN IF ti /= ri
                  THEN \* Parent banned: catch ErrorsException and fall back to child.
                       /\ stack' = [stack EXCEPT ![t][idx].tryInj = ri]
                       /\ UNCHANGED sharedVars
                       /\ UNCHANGED <<pc, req, curInj, observed,
                                      flushOrder, flushingInj, flushingMap>>
                  ELSE /\ ExitTopFrame(t, FALSE)
                       /\ UNCHANGED <<publishedAllocated, publishedJitBindings,
                                      stagedAllocated, stagedJitBindings,
                                      failedJitBindings, bannedKeys, isLoading,
                                      jitDisabled, lockHolder, surviving>>
             ELSE IF k = KAlias
                  THEN \* key.withoutAttributes() fallback to KBase (NO_JIT).
                       IF HasExplicit(ti, KBase) \/ HasJitInChain(ti, KBase)
                       THEN LET aliasBinding == [
                                    present     |-> TRUE,
                                    initialized |-> TRUE,
                                    deps        |-> {KBase},
                                    isAlias     |-> TRUE
                                ]
                                put == StagePut(ti, KAlias, aliasBinding)
                                newBanned == IF ti /= RootInjector
                                             THEN [bannedKeys EXCEPT
                                                     ![RootInjector] = @ \cup {KAlias}]
                                             ELSE bannedKeys
                            IN /\ stagedAllocated' = put.alloc
                               /\ stagedJitBindings' = put.staged
                               /\ bannedKeys' = newBanned
                               /\ surviving' = surviving \cup {<<ti, KAlias>>}
                               /\ IF jitCreationDepth = 1
                                  THEN /\ jitCreationDepth' = 0
                                       /\ pc' = [pc EXCEPT ![t] = "flushing"]
                                       /\ req' = [req EXCEPT ![t] = NullReq]
                                       /\ stack' = [stack EXCEPT ![t] = <<>>]
                                       /\ flushOrder' = [flushOrder EXCEPT ![t] = put.dirty]
                                       /\ dirtyStaged' = <<>>
                                       /\ inFlight' = {}
                                       /\ UNCHANGED <<curInj, observed,
                                                      flushingInj, flushingMap>>
                                  ELSE /\ jitCreationDepth' = jitCreationDepth - 1
                                       /\ dirtyStaged' = put.dirty
                                       /\ inFlight' = inFlight \cup {<<ti, KAlias>>}
                                       /\ LET popped == SubSeq(stk, 1, idx - 1)
                                          IN stack' = [stack EXCEPT ![t] = popped]
                                       /\ UNCHANGED <<pc, req, curInj, observed,
                                                      flushOrder, flushingInj,
                                                      flushingMap>>
                               /\ UNCHANGED <<publishedAllocated,
                                              publishedJitBindings,
                                              failedJitBindings, isLoading,
                                              jitDisabled, lockHolder>>
                       ELSE IF ti /= ri
                            THEN /\ stack' = [stack EXCEPT ![t][idx].tryInj = ri]
                                 /\ UNCHANGED sharedVars
                                 /\ UNCHANGED <<pc, req, curInj, observed,
                                                flushOrder, flushingInj, flushingMap>>
                            ELSE /\ ExitTopFrame(t, FALSE)
                                 /\ UNCHANGED <<publishedAllocated,
                                                publishedJitBindings,
                                                stagedAllocated,
                                                stagedJitBindings,
                                                failedJitBindings, bannedKeys,
                                                isLoading, jitDisabled,
                                                lockHolder, surviving>>
                  ELSE \* JitKeys: stage uninitialized ConstructorBindingImpl and
                       \* enter constructors.get(ip) (isLoading = TRUE).
                       LET initBinding == [
                               present     |-> TRUE,
                               initialized |-> FALSE,
                               deps        |-> {},
                               isAlias     |-> FALSE
                           ]
                           put == StagePut(ti, k, initBinding)
                       IN /\ stagedAllocated' = put.alloc
                          /\ stagedJitBindings' = put.staged
                          /\ dirtyStaged' = put.dirty
                          /\ isLoading' = [isLoading EXCEPT ![ti][k] = TRUE]
                          /\ inFlight' = inFlight \cup {<<ti, k>>}
                          /\ stack' = [stack EXCEPT ![t][idx].phase = "initializing"]
                          /\ UNCHANGED <<publishedAllocated, publishedJitBindings,
                                         jitCreationDepth, failedJitBindings,
                                         bannedKeys, jitDisabled, lockHolder,
                                         surviving, pc, req, curInj, observed,
                                         flushOrder, flushingInj, flushingMap>>

\* 5. Inside initializeJitBinding: resolve a dependency d (including circular
\*    staged references, explicit KBase, KAlias, or recursive JIT creation).
CreateFrameResolveDep(t) ==
    /\ pc[t] = "creating"
    /\ lockHolder = t
    /\ stack[t] /= <<>>
    /\ LET stk == stack[t]
           idx == Len(stk)
           f   == stk[idx]
           ti  == f.tryInj
           k   == f.key
       IN /\ f.phase = "initializing"
          /\ f.deps = {}
          /\ \E d \in LookupKeys \ {k} :
                 LET newDeps == f.deps \cup {d}
                        updFrame == [f EXCEPT !.deps = newDeps]
                        updStaged == [stagedJitBindings EXCEPT
                                          ![ti][k].deps = newDeps]
                    IN IF HasExplicit(ti, d)
                       THEN /\ stagedJitBindings' = updStaged
                            /\ stack' = [stack EXCEPT ![t][idx] = updFrame]
                            /\ UNCHANGED <<publishedAllocated,
                                           publishedJitBindings,
                                           stagedAllocated, dirtyStaged,
                                           jitCreationDepth, failedJitBindings,
                                           bannedKeys, isLoading, jitDisabled,
                                           lockHolder, inFlight, surviving, pc,
                                           req, curInj, observed, flushOrder,
                                           flushingInj, flushingMap>>
                       ELSE IF HasJitInChain(ti, d)
                            THEN \* Found in staged (circular!) or published.
                                 LET nextFail == f.failed \/ jitDisabled[ti]
                                 IN /\ stagedJitBindings' = updStaged
                                    /\ stack' = [stack EXCEPT ![t][idx] =
                                                     [updFrame EXCEPT !.failed = nextFail]]
                                    /\ UNCHANGED <<publishedAllocated,
                                                   publishedJitBindings,
                                                   stagedAllocated, dirtyStaged,
                                                   jitCreationDepth, failedJitBindings,
                                                   bannedKeys, isLoading, jitDisabled,
                                                   lockHolder, inFlight, surviving, pc,
                                                   req, curInj, observed, flushOrder,
                                                   flushingInj, flushingMap>>
                            ELSE IF f.failed /\ d \in failedJitBindings[ti]
                                 THEN \* Short-circuit on isFailedJitBinding /\ errors.hasErrors.
                                      /\ stagedJitBindings' = updStaged
                                      /\ stack' = [stack EXCEPT ![t][idx] = updFrame]
                                      /\ UNCHANGED <<publishedAllocated,
                                                     publishedJitBindings,
                                                     stagedAllocated, dirtyStaged,
                                                     jitCreationDepth, failedJitBindings,
                                                     bannedKeys, isLoading, jitDisabled,
                                                     lockHolder, inFlight, surviving, pc,
                                                     req, curInj, observed, flushOrder,
                                                     flushingInj, flushingMap>>
                                 ELSE /\ jitCreationDepth < MaxDepth
                                      /\ IF jitDisabled[ti]
                                         THEN /\ stagedJitBindings' = updStaged
                                              /\ stack' = [stack EXCEPT ![t][idx] =
                                                               [updFrame EXCEPT !.failed = TRUE]]
                                              /\ UNCHANGED <<publishedAllocated,
                                                             publishedJitBindings,
                                                             stagedAllocated,
                                                             dirtyStaged,
                                                             jitCreationDepth,
                                                             failedJitBindings,
                                                             bannedKeys, isLoading,
                                                             jitDisabled, lockHolder,
                                                             inFlight, surviving, pc,
                                                             req, curInj, observed,
                                                             flushOrder, flushingInj,
                                                             flushingMap>>
                                         ELSE \* Recursive getBindingOrThrow -> beginJitCreation().
                                              LET childTry == IF ParentOf(ti) /= "None"
                                                              THEN ParentOf(ti)
                                                              ELSE ti
                                                  childFrame == [
                                                      reqInj  |-> ti,
                                                      tryInj  |-> childTry,
                                                      key     |-> d,
                                                      phase   |-> "try_create",
                                                      deps    |-> {},
                                                      failed  |-> FALSE
                                                  ]
                                              IN /\ stagedJitBindings' = updStaged
                                                 /\ jitCreationDepth' = jitCreationDepth + 1
                                                 /\ stack' = [stack EXCEPT ![t] =
                                                                  Append([stk EXCEPT ![idx] = updFrame],
                                                                         childFrame)]
                                                 /\ UNCHANGED <<publishedAllocated,
                                                                publishedJitBindings,
                                                                stagedAllocated,
                                                                dirtyStaged,
                                                                failedJitBindings,
                                                                bannedKeys, isLoading,
                                                                jitDisabled, lockHolder,
                                                                inFlight, surviving, pc,
                                                                req, curInj, observed,
                                                                flushOrder, flushingInj,
                                                                flushingMap>>

\* 6. Direct failure during initializeJitBinding (e.g., missing dependency,
\*    TypeListener error, or child-only requirement failing in root).
CreateFrameInjectError(t) ==
    /\ pc[t] = "creating"
    /\ lockHolder = t
    /\ stack[t] /= <<>>
    /\ LET idx == Len(stack[t])
           f   == stack[t][idx]
       IN /\ f.phase = "initializing"
          /\ ~f.failed
          /\ stack' = [stack EXCEPT ![t][idx].failed = TRUE]
          /\ UNCHANGED sharedVars
          /\ UNCHANGED <<pc, req, curInj, observed,
                         flushOrder, flushingInj, flushingMap>>

\* 7. Exit initializeJitBinding: clear isLoading, either commit staged binding
\*    (banKeyInParent) or run removeFailedJitBinding(binding, null) + cleanup.
CreateFrameFinishInit(t) ==
    /\ pc[t] = "creating"
    /\ lockHolder = t
    /\ stack[t] /= <<>>
    /\ LET stk == stack[t]
           idx == Len(stk)
           f   == stk[idx]
           ti  == f.tryInj
           ri  == f.reqInj
           k   == f.key
       IN /\ f.phase = "initializing"
          /\ isLoading' = [isLoading EXCEPT ![ti][k] = FALSE]
          /\ IF ~f.failed /\ k \notin failedJitBindings[ti]
             THEN /\ stagedJitBindings' = [stagedJitBindings EXCEPT
                                               ![ti][k].initialized = TRUE]
                  /\ surviving' = surviving \cup {<<ti, k>>}
                  /\ bannedKeys' = IF ti /= RootInjector
                                   THEN [bannedKeys EXCEPT
                                             ![RootInjector] = @ \cup {k}]
                                   ELSE bannedKeys
                  /\ ExitTopFrame(t, TRUE)
                  /\ UNCHANGED <<publishedAllocated, publishedJitBindings,
                                 stagedAllocated, failedJitBindings,
                                 jitDisabled, lockHolder>>
             ELSE \* Failed: removeFailedJitBinding(binding, null) + cleanup().
                  LET res      == CleanupOutcome(ti, k, f.deps)
                      remPairs == {<<ti, rk>> : rk \in res.removed}
                  IN /\ stagedJitBindings' = [stagedJitBindings EXCEPT
                                                ![ti] = RemoveKeysFromMap(@, res.removed)]
                     /\ publishedJitBindings' = [publishedJitBindings EXCEPT
                                                   ![ti] = RemoveKeysFromMap(@, res.removed)]
                     /\ failedJitBindings' = [failedJitBindings EXCEPT
                                                ![ti] = @ \cup res.failedAdds]
                     /\ surviving' = surviving \ remPairs
                     /\ IF ti /= ri /\ ~jitDisabled[ri]
                        THEN \* ChildInjector catches root failure and tries locally.
                             /\ stack' = [stack EXCEPT ![t][idx] = [
                                    reqInj |-> ri,
                                    tryInj |-> ri,
                                    key    |-> k,
                                    phase  |-> "try_create",
                                    deps   |-> {},
                                    failed |-> FALSE
                                ]]
                             /\ UNCHANGED <<publishedAllocated, stagedAllocated,
                                            dirtyStaged, jitCreationDepth,
                                            bannedKeys, jitDisabled, lockHolder,
                                            inFlight, pc, req, curInj, observed,
                                            flushOrder, flushingInj, flushingMap>>
                        ELSE /\ ExitTopFrame(t, FALSE)
                             /\ UNCHANGED <<publishedAllocated, stagedAllocated,
                                            bannedKeys, jitDisabled, lockHolder>>

\* 8. Outermost endJitCreation(): flush dirtyStaged injector-by-injector and
\*    entry-by-entry into publishedJitBindings (partial putAll visibility).
FlushNextInjector(t) ==
    /\ pc[t] = "flushing"
    /\ lockHolder = t
    /\ flushingInj[t] = "None"
    /\ flushOrder[t] /= <<>>
    /\ LET inj    == Head(flushOrder[t])
           staged == stagedJitBindings[inj]
           hasAny == stagedAllocated[inj] /\ MapKeys(staged) /= {}
       IN /\ stagedAllocated' = [stagedAllocated EXCEPT ![inj] = FALSE]
          /\ stagedJitBindings' = [stagedJitBindings EXCEPT ![inj] = EmptyKeyMap]
          /\ flushOrder' = [flushOrder EXCEPT ![t] = Tail(@)]
          /\ IF hasAny
             THEN /\ flushingInj' = [flushingInj EXCEPT ![t] = inj]
                  /\ flushingMap' = [flushingMap EXCEPT ![t] = staged]
                  /\ publishedAllocated' = [publishedAllocated EXCEPT ![inj] = TRUE]
             ELSE /\ UNCHANGED <<publishedAllocated, flushingInj, flushingMap>>
          /\ UNCHANGED <<publishedJitBindings, dirtyStaged, jitCreationDepth,
                         failedJitBindings, bannedKeys, isLoading, jitDisabled,
                         lockHolder, inFlight, surviving, pc, req, curInj,
                         observed, stack>>

FlushPutEntry(t) ==
    /\ pc[t] = "flushing"
    /\ lockHolder = t
    /\ flushingInj[t] /= "None"
    /\ LET inj == flushingInj[t]
           rem == MapKeys(flushingMap[t])
       IN /\ rem /= {}
          /\ \E k \in rem :
                 /\ publishedJitBindings' =
                        [publishedJitBindings EXCEPT ![inj][k] = flushingMap[t][k]]
                 /\ flushingMap' = [flushingMap EXCEPT ![t][k] = NullBinding]
          /\ UNCHANGED <<publishedAllocated, stagedAllocated, stagedJitBindings,
                         dirtyStaged, jitCreationDepth, failedJitBindings,
                         bannedKeys, isLoading, jitDisabled, lockHolder,
                         inFlight, surviving, pc, req, curInj, observed, stack,
                         flushOrder, flushingInj>>

FlushFinishInjector(t) ==
    /\ pc[t] = "flushing"
    /\ lockHolder = t
    /\ flushingInj[t] /= "None"
    /\ MapKeys(flushingMap[t]) = {}
    /\ flushingInj' = [flushingInj EXCEPT ![t] = "None"]
    /\ flushingMap' = [flushingMap EXCEPT ![t] = EmptyKeyMap]
    /\ UNCHANGED <<sharedVars, pc, req, curInj, observed, stack, flushOrder>>

FlushComplete(t) ==
    /\ pc[t] = "flushing"
    /\ lockHolder = t
    /\ flushingInj[t] = "None"
    /\ flushOrder[t] = <<>>
    /\ lockHolder' = "None"
    /\ ReturnToIdle(t)
    /\ UNCHANGED <<publishedAllocated, publishedJitBindings,
                   stagedAllocated, stagedJitBindings, dirtyStaged,
                   jitCreationDepth, failedJitBindings, bannedKeys, isLoading,
                   jitDisabled, inFlight, surviving>>

Next ==
    \E t \in Threads :
        \/ StartLookup(t)
        \/ LockFreeScanStep(t)
        \/ FinishLockFreeRead(t)
        \/ AcquireLockAndCheck(t)
        \/ ReleaseLockAndFinish(t)
        \/ CreateFrameTry(t)
        \/ CreateFrameResolveDep(t)
        \/ CreateFrameInjectError(t)
        \/ CreateFrameFinishInit(t)
        \/ FlushNextInjector(t)
        \/ FlushPutEntry(t)
        \/ FlushFinishInjector(t)
        \/ FlushComplete(t)

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Safety invariants *)

LOCAL IsFlushing ==
    \E t \in Threads : pc[t] = "flushing"

\* Lock-free readers and publishedJitBindings never expose an uninitialized,
\* in-flight, or rolled-back binding (nor one with a missing dependency).
NoUninitializedVisible ==
    /\ \A inj \in Injectors :
           \A k \in PublishedKeys(inj) :
               LET b == publishedJitBindings[inj][k]
               IN /\ b.initialized
                  /\ <<inj, k>> \notin inFlight
                  /\ \A d \in b.deps : DepSatisfied(inj, d)
    /\ \A t \in Threads :
           (pc[t] = "lf_done" /\ observed[t].kind \notin {"None", "NotFound", "Disallowed"})
           => (observed[t].kind = "Explicit" \/
               ( /\ observed[t].kind = "Jit"
                 /\ observed[t].initialized
                 /\ ~observed[t].inFlightAtRead
                 /\ observed[t].depsOkAtRead ))

\* Every completed reader (lock-free or under lock()) observes an authoritative
\* published/explicit binding, respects parent precedence and jitDisabled/NO_JIT,
\* or misses to the lock and observes the clean authoritative state.
ConsistentLookup ==
    \A t \in Threads :
        /\ (pc[t] = "lf_done") =>
               LET r == req[t]
                   o == observed[t]
               IN \/ (HasExplicit(r.inj, r.key) /\
                      o.kind = "Explicit" /\
                      o.inj = ExplicitOwner(r.inj, r.key) /\
                      o.key = r.key)
                  \/ (IsJitDisallowed(r.inj, r.mode) /\
                      o.kind = "Disallowed" /\
                      HasPublishedInChain(r.inj, r.key))
                  \/ (~IsJitDisallowed(r.inj, r.mode) /\
                      o.kind = "Jit" /\
                      o.initialized /\
                      ~o.inFlightAtRead /\
                      ~o.shadowedAtRead /\
                      (o.inj = r.inj \/ ParentOf(r.inj) = o.inj))
        /\ (pc[t] = "locked_done") =>
               LET r == req[t]
                   o == observed[t]
               IN /\ lockHolder = t
                  /\ jitCreationDepth = 0
                  /\ \A inj \in Injectors : StagedKeys(inj) = {}
                  /\ IF HasJitInChain(r.inj, r.key)
                     THEN LET owner == JitOwnerInChain(r.inj, r.key)
                              b     == GetLocalJit(owner, r.key)
                          IN IF IsJitDisallowed(r.inj, r.mode)
                             THEN o.kind = "Disallowed"
                             ELSE /\ o.kind = "Jit"
                                  /\ o.inj = owner
                                  /\ o.key = r.key
                                  /\ o.initialized = b.initialized
                                  /\ o.depsOkAtRead
                                  /\ ~o.inFlightAtRead
                     ELSE IF r.mode = "EXISTING_ONLY"
                          THEN o.kind = "NotFound"
                          ELSE (jitDisabled[r.inj] /\ o.kind = "Disallowed")

\* Once the outermost creation scope exits (jitCreationDepth = 0 and flush
\* finished), stagedJitBindings, dirtyStaged, and isLoading are empty and all
\* surviving initialized bindings are published.
CleanAfterOutermostExit ==
    (jitCreationDepth = 0 /\ ~IsFlushing) =>
        /\ dirtyStaged = <<>>
        /\ inFlight = {}
        /\ \A p \in surviving : p[2] \in PublishedKeys(p[1])
        /\ \A inj \in Injectors :
               /\ ~stagedAllocated[inj]
               /\ stagedJitBindings[inj] = EmptyKeyMap
               /\ \A k \in JitKeys : ~isLoading[inj][k]
               /\ \A k \in PublishedKeys(inj) :
                      publishedJitBindings[inj][k].initialized

====
