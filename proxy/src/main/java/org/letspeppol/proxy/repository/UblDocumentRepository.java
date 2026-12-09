package org.letspeppol.proxy.repository;

import org.letspeppol.proxy.model.UblDocument;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Pageable;
import org.letspeppol.proxy.model.DocumentDirection;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UblDocumentRepository extends JpaRepository<UblDocument, UUID> {
    // Serialize PHOSS imports for a recipient even when there is no registry row to lock.
    @Query(value = "select 1 from pg_advisory_xact_lock(1346916179, hashtext(:recipient))", nativeQuery = true)
    int lockPhossInbox(@Param("recipient") String recipient);

    Optional<UblDocument> findByHashAndOwnerPeppolId(String hash, String ownerPeppolId);

    Optional<UblDocument> findByIdAndOwnerPeppolId(UUID id, String ownerPeppolId);

    List<UblDocument> findByIdInAndOwnerPeppolId(Collection<UUID> ids, String ownerPeppolId);

    List<UblDocument> findAllByDirectionAndScheduledOnBeforeAndAccessPointIsNull(DocumentDirection direction, Instant before, Pageable pageable);

    List<UblDocument> findAllByDirectionAndProcessedOnIsNullAndAccessPointIsNotNull(DocumentDirection documentDirection, Pageable updatedOn);

    Optional<UblDocument> findByAccessPointIdAndOwnerPeppolId(String accessPointId, String ownerPeppolId);

    long countByOwnerPeppolIdAndDirectionAndScheduledOnBetween(
            String ownerPeppolId,
            DocumentDirection direction,
            Instant startInclusive,
            Instant endExclusive
    );

    long countByOwnerPeppolIdAndPartnerPeppolIdAndDirectionAndScheduledOnBetween(
            String ownerPeppolId,
            String partnerPeppolId,
            DocumentDirection direction,
            Instant startInclusive,
            Instant endExclusive
    );

    @Query("""
        select d
        from UblDocument d
        where d.ownerPeppolId = :ownerPeppolId
          and d.downloadCount = :downloadCount
          and d.direction in :directions
          and d.accessPoint is not null
        order by d.createdOn asc
    """)
    List<UblDocument> findAllNewByOwnerPeppolId(
            @Param("ownerPeppolId") String ownerPeppolId,
            @Param("downloadCount") int downloadCount,
            @Param("directions") Collection<DocumentDirection> directions,
            Pageable pageable
    );

    @Query("""
        select d
        from UblDocument d, AppLink l
        where l.id.linkedUid = :uid
          and l.id.peppolId = d.ownerPeppolId
          and d.downloadCount = :downloadCount
          and d.direction in :directions
          and d.accessPoint is not null
        order by d.createdOn desc
    """)
    List<UblDocument> findAllNewByLinkedUid(
            @Param("uid") UUID uid,
            @Param("downloadCount") int downloadCount,
            @Param("directions") Collection<DocumentDirection> directions,
            Pageable pageable
    );
}
