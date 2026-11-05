/*
 * Copyright contributors to Besu.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package org.hyperledger.besu.ethereum.eth.transactions;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static org.hyperledger.besu.ethereum.core.kzg.CKZG4844Helper.CELLS_TO_RECOVER_BLOB;
import static org.hyperledger.besu.ethereum.core.kzg.CKZG4844Helper.CELL_PROOFS_PER_BLOB;
import static org.hyperledger.besu.ethereum.eth.manager.peertask.PeerTaskExecutorResponseCode.SUCCESS;

import org.hyperledger.besu.datatypes.Hash;
import org.hyperledger.besu.ethereum.chain.BlockAddedEvent;
import org.hyperledger.besu.ethereum.chain.BlockAddedObserver;
import org.hyperledger.besu.ethereum.core.Transaction;
import org.hyperledger.besu.ethereum.core.kzg.BlobsWithCommitments;
import org.hyperledger.besu.ethereum.core.kzg.CKZG4844Helper;
import org.hyperledger.besu.ethereum.core.kzg.Cell;
import org.hyperledger.besu.ethereum.core.kzg.CellMask;
import org.hyperledger.besu.ethereum.core.kzg.CellsWithMask;
import org.hyperledger.besu.ethereum.eth.EthProtocol;
import org.hyperledger.besu.ethereum.eth.manager.EthContext;
import org.hyperledger.besu.ethereum.eth.manager.EthPeer;
import org.hyperledger.besu.ethereum.eth.manager.peertask.PeerTaskExecutorResult;
import org.hyperledger.besu.ethereum.eth.manager.peertask.task.GetCellsFromPeerTask;
import org.hyperledger.besu.ethereum.eth.transactions.TransactionPool.TransactionResubmitter;
import org.hyperledger.besu.ethereum.p2p.rlpx.wire.Capability;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.SequencedMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TransactionsLimbo implements TransactionsAnnouncedListener, BlockAddedObserver {

  private static final Logger LOG = LoggerFactory.getLogger(TransactionsLimbo.class);

  /**
   * How much of what the limbo holds is kept, in KiB, before the least useful entries are dropped.
   *
   * <p>Weight rather than a count of entries: an entry holds nothing until a sampling round ends
   * short, and up to every cell of every blob of its transaction afterwards, so the two differ by
   * three orders of magnitude and a count would describe a ceiling anywhere between a few MiB and
   * more than a GiB.
   */
  private static final int MAX_INCOMPLETE_BLOBS_KIB = 32 * 1024;

  /** How often this node takes on the provider role for a transaction, holding all of its cells. */
  private static final int PROVIDER_PERCENTAGE = 15;

  /** How many transactions may be tracked as announced but not yet received. */
  private static final int MAX_ANNOUNCED_BLOBS = 1_000;

  /**
   * How long a transaction is sampled for before it is given up on. The entry is rewritten by every
   * round that retrieves something, so this bounds the time without progress, not the total.
   */
  private static final Duration INCOMPLETE_BLOB_TTL = Duration.ofMinutes(5);

  /**
   * How long announcements are kept for a transaction that never arrives. Refreshed by every
   * announcement, so this bounds the silence, not the age.
   */
  private static final Duration ANNOUNCEMENT_TTL = Duration.ofMinutes(5);

  /** A cell is {@link Cell#SIZE} bytes, and the weigher counts in KiB. */
  private static final int KIB_PER_CELL = Cell.SIZE / 1024;

  /**
   * A blob costs this much in KiB whatever has been retrieved for it: {@link
   * CKZG4844Helper#CELL_PROOFS_PER_BLOB} proofs of 48 bytes each, plus its commitment and versioned
   * hash. The transaction body around them is noise by comparison.
   */
  private static final int KIB_PER_BLOB_SIDECAR = (CELL_PROOFS_PER_BLOB * 48 + 48 + 32) / 1024 + 1;

  private final Random random;
  private final EthContext ethContext;
  private final Supplier<CellMask> custodyColumnsSupplier;
  private final TransactionResubmitter transactionResubmitter;
  private final Predicate<Hash> isTransactionAlreadyPooled;
  private final Cache<Hash, SequencedMap<EthPeer, CellMask>> peersAndMasksByHash;
  private final Cache<Hash, IncompleteBlob> incompleteBlobByHash;
  private final Map<Hash, List<InProgressGetCellsTask>> inProgressGetCellsTaskByHash =
      new ConcurrentHashMap<>();

  TransactionsLimbo(
      final EthContext ethContext,
      final Supplier<CellMask> customColumnsSupplier,
      final TransactionResubmitter transactionResubmitter,
      final Predicate<Hash> isTransactionAlreadyPooled) {
    this(
        ethContext,
        customColumnsSupplier,
        transactionResubmitter,
        isTransactionAlreadyPooled,
        new Random());
  }

  /** Visible for testing, so that the sampling policy can be made to decide predictably. */
  TransactionsLimbo(
      final EthContext ethContext,
      final Supplier<CellMask> customColumnsSupplier,
      final TransactionResubmitter transactionResubmitter,
      final Predicate<Hash> isTransactionAlreadyPooled,
      final Random random) {
    this.random = random;
    this.ethContext = ethContext;
    this.custodyColumnsSupplier = customColumnsSupplier;
    this.transactionResubmitter = transactionResubmitter;
    this.isTransactionAlreadyPooled = isTransactionAlreadyPooled;
    // Announcements are small and uniform, so a count is a fair bound for them; expiry is what
    // forgets the ones never followed by the transaction itself.
    this.peersAndMasksByHash =
        Caffeine.newBuilder()
            .maximumSize(MAX_ANNOUNCED_BLOBS)
            .expireAfterAccess(ANNOUNCEMENT_TTL)
            .build();
    this.incompleteBlobByHash =
        Caffeine.newBuilder()
            .weigher(
                (Hash _, IncompleteBlob blob) ->
                    weighInKiB(blob.tx.getBlobCount(), heldCellsOf(blob)))
            .maximumWeight(MAX_INCOMPLETE_BLOBS_KIB)
            .expireAfterWrite(INCOMPLETE_BLOB_TTL)
            .build();
  }

  boolean isIncompleteBlob(final Transaction transaction) {
    if (transaction.getType().supportsBlob()) {
      final BlobsWithCommitments bwc = transaction.getBlobsWithCommitments().orElseThrow();
      if (bwc.hasBlobData()) {
        // case of blob retrieved in full by PooledTransaction version < eth/72
        // no need to fetch cells for it
        LOG.trace("Complete blob {} received from peer pre eth/72", transaction.getHash());
        removeTrackingFor(transaction.getHash());
        return false;
      }
      return bwc.getCellMask().isEmpty();
    }
    return false;
  }

  void addIncompleteBlob(
      final Transaction transaction,
      final boolean isLocal,
      final boolean hasPriority,
      final byte score) {

    final Hash txHash = transaction.getHash();

    if (incompleteBlobByHash.getIfPresent(txHash) != null) {
      LOG.trace("Ignoring already known incomplete blob {}", txHash);
      return;
    }

    final CellMask requestMask = getCellMask();
    final TxMetadata txMetadata = new TxMetadata(isLocal, hasPriority, score);
    final IncompleteBlob incompleteBlob =
        new IncompleteBlob(transaction, txMetadata, requestMask, emptyList());

    synchronized (this) {
      incompleteBlobByHash.put(txHash, incompleteBlob);
      if (hasEnoughAnnouncements(txHash, requestMask)) {
        // get cells directly
        LOG.trace("Processing added incomplete blob directly {}", incompleteBlob);
        processGetCells(txHash);
      } else {
        // wait for more announcements
        LOG.trace("Added incomplete blob {} waiting for more announcements", incompleteBlob);
      }
    }
  }

  private synchronized void removeTrackingFor(final Hash hash) {
    peersAndMasksByHash.invalidate(hash);
    incompleteBlobByHash.invalidate(hash);
    LOG.atTrace()
        .setMessage(
            "Removed tracking for hash {}, peersByHash size {}, incompleteBlobByHash size {}, inProgressGetCellsTaskByHash {}")
        .addArgument(hash)
        .addArgument(peersAndMasksByHash::estimatedSize)
        .addArgument(incompleteBlobByHash::estimatedSize)
        .addArgument(inProgressGetCellsTaskByHash)
        .log();
  }

  @Override
  public void onBlockAdded(final BlockAddedEvent event) {
    event.getAddedTransactions().stream()
        .map(Transaction::getHash)
        .forEach(this::removeTrackingFor);
  }

  @Override
  public void onTransactionsAnnounced(
      final EthPeer peer, final List<TransactionAnnouncement> announcements) {
    announcements.stream()
        .filter(txAnnouncement -> txAnnouncement.type().supportsBlob())
        .filter(_ -> supportsEth72(peer))
        .forEach(txAnnouncement -> receivedSparseBlobAnnouncement(peer, txAnnouncement));
  }

  private boolean supportsEth72(final EthPeer peer) {
    if (peer.getAgreedCapabilities().stream().anyMatch(EthProtocol::isEth72Compatible)) {
      return true;
    }
    LOG.atTrace()
        .setMessage("Ignoring announcement from peer with capability not supporting eth/72: {}")
        .addArgument(() -> logPeer(peer))
        .log();
    return false;
  }

  private void receivedSparseBlobAnnouncement(
      final EthPeer peer, final TransactionAnnouncement blobAnnouncement) {
    final Hash txHash = blobAnnouncement.hash();

    if (isTransactionAlreadyPooled.test(txHash)) {
      removeTrackingFor(txHash);
      LOG.atTrace()
          .setMessage("Ignoring announcement for already pooled tx {} from peer {}")
          .addArgument(txHash)
          .addArgument(() -> logPeer(peer))
          .log();
    } else {
      synchronized (this) {
        SequencedMap<EthPeer, CellMask> peersMasks =
            peersAndMasksByHash.get(txHash, _ -> new LinkedHashMap<>());

        // search for new announcement from existing peer
        final CellMask existingPeerMask = peersMasks.get(peer);
        if (existingPeerMask != null) {
          if (existingPeerMask.equals(blobAnnouncement.cellMask())) {
            // penalize peer sending duplicate announcements and exit
            LOG.atTrace()
                .setMessage(
                    "Peer {} sent a duplicate announcement, existing mask {} announcement {}")
                .addArgument(() -> logPeer(peer))
                .addArgument(existingPeerMask)
                .addArgument(blobAnnouncement::cellMask)
                .log();
            peer.recordUselessResponse("Duplicate announcement");
            return;
          }
          // merge the incoming mask into the existing one
          LOG.atTrace()
              .setMessage(
                  "Peer {} sent an update announcement, merging it in existing mask {} announcement {}")
              .addArgument(() -> logPeer(peer))
              .addArgument(existingPeerMask)
              .addArgument(blobAnnouncement::cellMask)
              .log();
          peersMasks.put(peer, existingPeerMask.union(blobAnnouncement.cellMask()));
        } else {
          peersMasks.put(peer, blobAnnouncement.cellMask());
        }
        final IncompleteBlob incompleteBlob = incompleteBlobByHash.getIfPresent(txHash);
        if (incompleteBlob != null) {
          if (hasEnoughAnnouncements(peersMasks, incompleteBlob.requestMask)) {
            LOG.atTrace()
                .setMessage(
                    "New blob announcement for incomplete blob {} now has enough announcements {}={}, retrieving cells")
                .addArgument(incompleteBlob)
                .addArgument(peersMasks::size)
                .addArgument(() -> logPeersAndMasks(peersMasks))
                .log();
            processGetCells(txHash);
          } else {
            LOG.atTrace()
                .setMessage(
                    "New blob announcement for incomplete blob {} still has not enough announcements {}={}")
                .addArgument(incompleteBlob)
                .addArgument(peersMasks::size)
                .addArgument(() -> logPeersAndMasks(peersMasks))
                .log();
          }
        } else {
          LOG.atTrace()
              .setMessage(
                  "New blob announcement for tx {} w/o incomplete blob; announcements {}={}")
              .addArgument(txHash)
              .addArgument(peersMasks::size)
              .addArgument(() -> logPeersAndMasks(peersMasks))
              .log();
        }
      }
    }
  }

  /**
   * The cells to gather for a transaction just received.
   *
   * <p>Never more than {@link CKZG4844Helper#CELLS_TO_RECOVER_BLOB} of them, however many are
   * wanted: any half of a blob's cells recovers the other half, so fetching more than half is
   * paying twice for the same data. The cells that were not asked for arrive by recovery once the
   * round completes, so a provider still ends up holding and serving every one of them, and a
   * custody obligation wider than half is still met in full.
   *
   * @return the cells to request, at most half of them
   */
  private CellMask getCellMask() {
    if (random.nextInt(100) < PROVIDER_PERCENTAGE) {
      // act as a provider for this transaction, holding every cell for other nodes to fetch
      return CellMask.FULL.randomSubset(CELLS_TO_RECOVER_BLOB, random);
    }
    final CellMask custodyCells = custodyColumnsSupplier.get();
    if (custodyCells.isEmpty()) {
      // A consensus client reporting an empty custody set leaves nothing to ask for, and a
      // transaction sampled with an empty mask would be parked holding no cells and asking for
      // none, which no round can ever complete. Sample it as a provider would instead: holding
      // cells nothing obliges this node to hold costs it a fetch, where the alternative is a
      // transaction it can neither serve nor pool.
      LOG.atDebug()
          .setMessage("Empty blob custody set reported, sampling as a provider instead")
          .log();
      return CellMask.FULL.randomSubset(CELLS_TO_RECOVER_BLOB, random);
    }
    return custodyCells.randomSubset(CELLS_TO_RECOVER_BLOB, random);
  }

  private boolean hasEnoughAnnouncements(final Hash txHash, final CellMask requestedCellMask) {
    final SequencedMap<EthPeer, CellMask> peersAndMasks = peersAndMasksByHash.getIfPresent(txHash);
    return peersAndMasks != null && hasEnoughAnnouncements(peersAndMasks, requestedCellMask);
  }

  /**
   * Whether the peers that announced a transaction can, between them, cover the cells wanted of it.
   *
   * <p>At least two of them must have announced it, deliberately, even when one alone covers the
   * request: asking the only peer that announced a transaction tells that peer exactly which cells
   * this node lacks, and it is the peer best placed to make something of that. The cost is that a
   * transaction announced by a single peer is not sampled, and is dropped when its entry expires;
   * another peer announcing it in the meantime is what normally saves it.
   *
   * @param peersAndMasks what each peer announced, oldest first
   * @param requestedCellMask the cells wanted of the transaction
   * @return true if sampling can proceed
   */
  private boolean hasEnoughAnnouncements(
      final SequencedMap<EthPeer, CellMask> peersAndMasks, final CellMask requestedCellMask) {
    if (peersAndMasks.size() < 2) {
      return false;
    }

    final Iterator<CellMask> itMasks = peersAndMasks.values().iterator();
    CellMask unionMask = itMasks.next();
    while (!unionMask.containsAll(requestedCellMask)) {
      if (!itMasks.hasNext()) {
        return false;
      }
      unionMask = unionMask.union(itMasks.next());
    }

    return true;
  }

  @SuppressWarnings("MixedMutabilityReturnType")
  private synchronized Map<EthPeer, CellMask> getAnnouncingPeersFor(
      final Hash txHash, final CellMask cellMask) {
    final SequencedMap<EthPeer, CellMask> peersAndMasks = peersAndMasksByHash.getIfPresent(txHash);

    if (peersAndMasks == null) {
      return emptyMap();
    }

    final Map<EthPeer, CellMask> selectedPeers = new HashMap<>();
    // Taken newest first, and put back below unless they are being asked. An announcement is only
    // spent by being asked: one passed over because an earlier peer in this loop already covered
    // its cells may be the only peer holding part of a gap a later round has to fill.
    final List<Map.Entry<EthPeer, CellMask>> taken = new ArrayList<>();
    CellMask remainingMask = cellMask;

    while (!peersAndMasks.isEmpty() && !remainingMask.isEmpty()) {
      // prefer most recent peers
      final Map.Entry<EthPeer, CellMask> peerAndMask = peersAndMasks.pollLastEntry();
      taken.add(peerAndMask);
      // Only what is still missing: intersecting with the whole request instead would ask a peer
      // again for cells an earlier peer in this loop is already covering, which for a peer holding
      // everything means fetching a second full copy of the blob.
      final CellMask peerRequestMask = peerAndMask.getValue().intersection(remainingMask);
      if (peerRequestMask.isEmpty()) {
        continue;
      }
      selectedPeers.put(peerAndMask.getKey(), peerRequestMask);
      remainingMask = remainingMask.without(peerRequestMask);
    }

    // A request this round cannot cover in full is not made at all, so none of these peers is
    // asked and every one of them keeps its announcement.
    final boolean covered = remainingMask.isEmpty();
    // Oldest of the taken first, so that putting them back at the tail restores the order the
    // next round reads them in.
    for (int i = taken.size() - 1; i >= 0; i--) {
      final Map.Entry<EthPeer, CellMask> peerAndMask = taken.get(i);
      if (!covered || !selectedPeers.containsKey(peerAndMask.getKey())) {
        peersAndMasks.put(peerAndMask.getKey(), peerAndMask.getValue());
      }
    }

    return covered ? selectedPeers : emptyMap();
  }

  private void processGetCells(final Hash txHash) {
    ethContext
        .getScheduler()
        .scheduleServiceTask(
            () -> {
              final AtomicBoolean alreadyInProgress = new AtomicBoolean(true);

              final List<InProgressGetCellsTask> getCellsTasks =
                  inProgressGetCellsTaskByHash.computeIfAbsent(
                      txHash,
                      _ -> {
                        alreadyInProgress.set(false);
                        return new ArrayList<>();
                      });

              // need to re-check since this is executed async
              if (alreadyInProgress.get()) {
                LOG.trace(
                    "Skipping this get cells task since an existing one is already in progress task for blob {}, existing task {}",
                    txHash,
                    getCellsTasks);
                return;
              }

              try {
                // Not the blob captured when this task was scheduled: another round may have run
                // in between, narrowing the request and retrieving cells, or completing the
                // transaction altogether. Reading it here is what keeps progress moving forward.
                final IncompleteBlob trackedBlob = incompleteBlobByHash.getIfPresent(txHash);
                if (trackedBlob == null) {
                  LOG.trace("Blob {} is no longer tracked, nothing to sample", txHash);
                  return;
                }

                final Transaction blobTx = trackedBlob.tx;
                // What this round still has to fetch. It narrows as cells arrive, and if the round
                // ends short it becomes the request mask of the IncompleteBlob put back in the
                // cache, so a later announcement retries only the gap.
                CellMask missingMask = trackedBlob.requestMask;
                // One entry per blob, replaced as cells arrive
                final List<CellsWithMask> mergedReceivedCells = accumulatorsFor(trackedBlob);

                do {

                  final Map<EthPeer, CellMask> selectedPeers =
                      getAnnouncingPeersFor(blobTx.getHash(), missingMask);
                  if (selectedPeers.isEmpty()) {
                    LOG.trace("No more peers available for blob {}", trackedBlob);
                    break;
                  }

                  for (final Map.Entry<EthPeer, CellMask> entry : selectedPeers.entrySet()) {
                    LOG.atTrace()
                        .setMessage("Get cells for tx {} from peer {} with request mask {}")
                        .addArgument(trackedBlob)
                        .addArgument(() -> logPeer(entry.getKey()))
                        .addArgument(entry::getValue)
                        .log();

                    getCellsTasks.add(
                        new InProgressGetCellsTask(
                            entry.getKey(),
                            entry.getValue(),
                            onTxWorker(
                                () ->
                                    retrieveCellsFromPeer(
                                        entry.getKey(), blobTx, entry.getValue()))));
                  }

                  for (final InProgressGetCellsTask inProgressTask : getCellsTasks) {
                    try {
                      final List<CellsWithMask> receivedCells =
                          inProgressTask.future.get(10, TimeUnit.SECONDS);
                      for (int i = 0; i < receivedCells.size(); i++) {
                        mergedReceivedCells.set(
                            i, mergedReceivedCells.get(i).merge(receivedCells.get(i)));
                      }
                    } catch (InterruptedException | ExecutionException | TimeoutException e) {
                      LOG.debug(
                          "Failed to retrieve cells for blob {} for task {}",
                          trackedBlob,
                          inProgressTask,
                          e);
                    }
                  }

                  // every cell now held stops being missing, including any this round was not
                  // asking for, so the loop ends as soon as nothing is left to fetch
                  missingMask = missingMask.without(mergedReceivedCells.getFirst().getCellMask());

                } while (!missingMask.isEmpty());

                if (missingMask.isEmpty()) {
                  // Either way this round is the end of the road for the transaction: it goes back
                  // to the pool, or its blobs do not recover and no node would accept it. Both stop
                  // the tracking, so a later announcement does not start fetching its cells again.
                  recoverBlobsIfEnoughCells(addCellsToBlobs(blobTx, mergedReceivedCells))
                      .ifPresentOrElse(
                          cellsAddedTx -> {
                            final TxMetadata txMetadata = trackedBlob.txMetadata;
                            transactionResubmitter.submit(
                                cellsAddedTx,
                                txMetadata.isLocal,
                                txMetadata.hasPriority,
                                txMetadata.score);
                            LOG.debug("Received all requested cells for tx {}", trackedBlob);
                          },
                          () -> LOG.debug("Discarding unrecoverable blob tx {}", trackedBlob));
                  removeTrackingFor(blobTx.getHash());
                } else {
                  // keep what did arrive, so a later announcement only has to cover the gap
                  final IncompleteBlob updatedIncompleteBlob =
                      trackedBlob.withPartialCells(missingMask, mergedReceivedCells);
                  incompleteBlobByHash.put(blobTx.getHash(), updatedIncompleteBlob);
                  LOG.debug(
                      "Retrieved only part of the cells for tx {}, waiting for more announcements",
                      updatedIncompleteBlob);
                }
              } finally {
                inProgressGetCellsTaskByHash.remove(txHash);
              }
            })
        .whenComplete(
            (_, throwable) -> {
              if (throwable != null) {
                LOG.trace("Get cells for blob {} thrown", txHash, throwable);
              }
            });
  }

  /**
   * What an entry costs, in KiB, which is what {@link #MAX_INCOMPLETE_BLOBS_KIB} bounds.
   *
   * @param blobCount how many blobs the transaction carries
   * @param heldCells how many cells have been retrieved, counted across all of its blobs
   * @return its size in KiB, never zero, so that every entry remains evictable
   */
  static int weighInKiB(final int blobCount, final int heldCells) {
    return blobCount * KIB_PER_BLOB_SIDECAR + heldCells * KIB_PER_CELL;
  }

  private static int heldCellsOf(final IncompleteBlob incompleteBlob) {
    return incompleteBlob.retrievedCells.stream().mapToInt(cells -> cells.getCells().size()).sum();
  }

  /**
   * What this round starts from, one entry per blob: the cells earlier rounds already retrieved, so
   * that this one only has to fetch the rest.
   *
   * @param incompleteBlob the blob being sampled
   * @return one entry per blob of the transaction, mutable so a round can replace entries as cells
   *     arrive
   */
  private List<CellsWithMask> accumulatorsFor(final IncompleteBlob incompleteBlob) {
    final List<CellsWithMask> retrievedCells = incompleteBlob.retrievedCells;
    return IntStream.range(0, incompleteBlob.tx.getBlobCount())
        .mapToObj(
            blobIndex ->
                blobIndex < retrievedCells.size()
                    ? retrievedCells.get(blobIndex)
                    : CellsWithMask.EMPTY)
        .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
  }

  private List<CellsWithMask> retrieveCellsFromPeer(
      final EthPeer peer, final Transaction blobTx, final CellMask mask) {
    if (isTransactionAlreadyPooled.test(blobTx.getHash())) {
      removeTrackingFor(blobTx.getHash());
      LOG.atTrace()
          .setMessage("Skip get cells for already pooled tx {} from peer {}")
          .addArgument(blobTx::getHash)
          .addArgument(() -> logPeer(peer))
          .log();
      return List.of();
    }

    final GetCellsFromPeerTask task = new GetCellsFromPeerTask(blobTx, mask);
    final PeerTaskExecutorResult<List<CellsWithMask>> response =
        ethContext.getPeerTaskExecutor().executeAgainstPeer(task, peer);

    // GetCellsFromPeerTask verifies that the cells open their commitments, so a peer answering
    // with cells of its own invention has already been disconnected by the time we get here.
    if (response.responseCode().equals(SUCCESS) && response.result().isPresent()) {
      return response.result().get();
    }

    LOG.atDebug()
        .setMessage("Failed to get cells from peer {} for tx {} mask {}, reason {}")
        .addArgument(() -> logPeer(peer))
        .addArgument(blobTx::getHash)
        .addArgument(mask)
        .addArgument(response::responseCode)
        .log();
    return List.of();
  }

  private Transaction addCellsToBlobs(
      final Transaction blobTx, final List<CellsWithMask> receivedCells) {
    final BlobsWithCommitments incompleteBwc = blobTx.getBlobsWithCommitments().orElseThrow();

    return Transaction.builder()
        .copiedFrom(blobTx)
        .blobsWithCommitments(
            BlobsWithCommitments.createFromBlobCells(
                incompleteBwc.getKzgCommitments(),
                receivedCells,
                incompleteBwc.getKzgProofs(),
                incompleteBwc.getVersionedHashes()))
        .build();
  }

  /**
   * Rebuilds the blobs themselves when enough cells were sampled to do so.
   *
   * <p>Cells alone make a transaction poolable and servable, but not buildable: a block carries the
   * blobs, so until they exist this node has to keep the transaction out of the blocks it builds.
   * Recovery is what ends that, and it also yields the cells that were never sampled, so the node
   * goes on to serve every one of them.
   *
   * <p>A custody mask narrower than half the cells cannot be recovered from, which is inherent to
   * sampling rather than a gap: a node that wants to build with a blob transaction has to fetch at
   * least {@link CKZG4844Helper#CELLS_TO_RECOVER_BLOB} of its cells.
   *
   * <p>Recovery refuses a transaction whose cell proofs are not the proofs of the blobs its cells
   * recover to, which is a transaction no node will accept. There is nothing to be gained by
   * holding it or by asking for its cells again, so it is dropped.
   *
   * @param sampledTx a transaction holding the cells a round retrieved
   * @return the same transaction with its blobs recovered, unchanged if too few cells are held, or
   *     empty if its blobs cannot be recovered at all
   */
  private Optional<Transaction> recoverBlobsIfEnoughCells(final Transaction sampledTx) {
    final BlobsWithCommitments sampledBwc = sampledTx.getBlobsWithCommitments().orElseThrow();
    final int heldCells = sampledBwc.getCellMask().cardinality();
    if (heldCells < CELLS_TO_RECOVER_BLOB) {
      LOG.trace(
          "Holding {} cells of tx {}, too few to recover its blobs",
          heldCells,
          sampledTx.getHash());
      return Optional.of(sampledTx);
    }

    final long started = System.nanoTime();
    final BlobsWithCommitments recoveredBwc;
    try {
      recoveredBwc = CKZG4844Helper.recoverBlobs(sampledBwc);
    } catch (final IllegalArgumentException e) {
      LOG.debug("Blobs of tx {} do not recover: {}", sampledTx.getHash(), e.getMessage());
      return Optional.empty();
    }
    LOG.atTrace()
        .setMessage("Recovered {} blobs of tx {} from sampled cells took {}")
        .addArgument(() -> sampledBwc.getVersionedHashes().size())
        .addArgument(sampledTx::getHash)
        .addArgument(() -> Duration.ofNanos(System.nanoTime() - started))
        .log();

    return Optional.of(
        Transaction.builder().copiedFrom(sampledTx).blobsWithCommitments(recoveredBwc).build());
  }

  /**
   * Runs one peer's cell request on the transaction worker pool, and gives back a future for its
   * result.
   *
   * <p>{@link org.hyperledger.besu.ethereum.eth.manager.EthScheduler#scheduleTxWorkerTask} is fire
   * and forget, and a round has to wait on each peer's answer with a timeout, so the task completes
   * the future itself. The worker pool is still the right one: this is transaction pool work that
   * blocks on a peer.
   *
   * @param task the request to run
   * @return a future for what it returns
   */
  private <T> CompletableFuture<T> onTxWorker(final Supplier<T> task) {
    final CompletableFuture<T> future = new CompletableFuture<>();
    ethContext
        .getScheduler()
        .scheduleTxWorkerTask(
            () -> {
              try {
                future.complete(task.get());
              } catch (final RuntimeException e) {
                future.completeExceptionally(e);
              }
            });
    return future;
  }

  /** Peers and their masks, rendered compactly: {@link EthPeer#toString} runs to several lines. */
  private static String logPeersAndMasks(final SequencedMap<EthPeer, CellMask> peersAndMasks) {
    return peersAndMasks.entrySet().stream()
        .map(entry -> logPeer(entry.getKey()) + " " + entry.getValue())
        .collect(java.util.stream.Collectors.joining(", ", "[", "]"));
  }

  private static String logPeer(final EthPeer peer) {
    return peer.getLoggableId()
        + " "
        + peer.getConnection().getPeerInfo().getClientId()
        + " "
        + peer.getAgreedCapabilities().stream()
            .map(Capability::toString)
            .collect(java.util.stream.Collectors.joining(", ", "[", "]"));
  }

  private record TxMetadata(boolean isLocal, boolean hasPriority, byte score) {}

  private record InProgressGetCellsTask(
      EthPeer peer, CellMask cellMask, CompletableFuture<List<CellsWithMask>> future) {}

  /**
   * A blob transaction waiting for its cells.
   *
   * @param id order of arrival, for tracing
   * @param tx the transaction, whose sidecar holds no cells of its own
   * @param txMetadata what the pool needs to re-add it once it is complete
   * @param requestMask the cells still to fetch, not the ones originally wanted: it narrows as
   *     rounds retrieve cells, so a later announcement only retries the gap
   * @param retrievedCells what earlier rounds did retrieve, one entry per blob, empty until the
   *     first round ends short
   */
  private record IncompleteBlob(
      long id,
      Transaction tx,
      TxMetadata txMetadata,
      CellMask requestMask,
      List<CellsWithMask> retrievedCells) {

    private static final AtomicLong SEQUENCE = new AtomicLong(0);

    public IncompleteBlob(
        final Transaction tx,
        final TxMetadata txMetadata,
        final CellMask requestMask,
        final List<CellsWithMask> retrievedCells) {
      this(SEQUENCE.getAndIncrement(), tx, txMetadata, requestMask, retrievedCells);
    }

    private IncompleteBlob withPartialCells(
        final CellMask missingMask, final List<CellsWithMask> retrievedCells) {
      return new IncompleteBlob(id, tx, txMetadata, missingMask, retrievedCells);
    }

    @Override
    public @NonNull String toString() {
      return "["
          + id
          + "] tx="
          + tx.getHash()
          + ", txMetadata="
          + txMetadata
          + ", requestMask="
          + requestMask
          + ", retrievedCells="
          + retrievedCells
          + '}';
    }
  }
}
