package tn.weeding.agenceevenementielle.services.Reservation;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tn.weeding.agenceevenementielle.dto.produit.InstanceProduitResponseDto;
import tn.weeding.agenceevenementielle.dto.reservation.LigneReservationRequestDto;
import tn.weeding.agenceevenementielle.dto.reservation.LigneReservationResponseDto;
import tn.weeding.agenceevenementielle.entities.*;
import tn.weeding.agenceevenementielle.entities.enums.*;
import tn.weeding.agenceevenementielle.exceptions.CustomException;
import tn.weeding.agenceevenementielle.exceptions.ReservationException;
import tn.weeding.agenceevenementielle.repository.*;
import tn.weeding.agenceevenementielle.services.FactureServiceInterface;
import tn.weeding.agenceevenementielle.services.ProduitServiceInterface;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;


@Service
@RequiredArgsConstructor
@Slf4j
@Transactional
public class LigneReservationServiceImpl implements LigneReservationServiceInterface {

    private final LigneReservationRepository ligneReservationRepo;
    private final ReservationRepository reservationRepo;
    private final ProduitRepository produitRepo;
    private final InstanceProduitRepository instanceProduitRepo;
    private final InstanceProduitServiceInterface instanceProduitService;
    private final InstanceProduitServiceImpl instanceProduitServiceImpl;
    private final MontantReservationCalculService montantCalculService;
    private final ProduitServiceInterface produitService;
    private final MouvementStockRepository mouvementStockRepo;
    private final FactureServiceInterface factureService;
    private final UtilisateurRepository utilisateurRepo;
    private final UtilisateurRoleRepository utilisateurRoleRepo;

    // ============================================
    // CRÉATION ET AJOUT DE LIGNES
    // ============================================

    /**
     * Créer une nouvelle ligne de réservation
     * Vérifie la disponibilité et affecte automatiquement les instances si PRODUIT AVEC RÉFÉRENCE
     */
    @Override
    public LigneReservationResponseDto creerLigneReservation(LigneReservationRequestDto dto, Long idReservation, String username) {
        log.info("Ajout d'une ligne de réservation: Produit ID {} (Qté: {})", dto.getIdProduit(), dto.getQuantite());

        // Vérifier que la réservation existe
        Reservation reservation = reservationRepo.findById(idReservation)
                .orElseThrow(() -> new ReservationException.ReservationNotFoundException(
                        "Réservation avec ID " + idReservation + " introuvable"));

        // Vérifier que le produit existe
        Produit produit = produitRepo.findById(dto.getIdProduit())
                .orElseThrow(() -> new CustomException(
                        "Produit avec ID " + dto.getIdProduit() + " introuvable"));

        verifierDroitModificationLigne(reservation, null, dto.getDateDebut(), username);

        if (reservation.getStatutLivraisonRes().equals(StatutLivraison.EN_COURS)) {
            throw new CustomException("Réservation déjà en cours de préparation, veuillez contacter l'administration");
        }

        // Vérifier la disponibilité
        verifierDisponibilite(produit, dto.getQuantite(), dto.getDateDebut(), dto.getDateFin());

        // Créer la ligne de réservation
        LigneReservation ligne = new LigneReservation();
        ligne.setReservation(reservation);
        ligne.setProduit(produit);
        ligne.setQuantite(dto.getQuantite());
        ligne.setPrixUnitaire(produit.getPrixUnitaire());
        ligne.setDateDebut(dto.getDateDebut());
        ligne.setDateFin(dto.getDateFin());
        ligne.setObservations(dto.getObservations());

        if (dto.getDateDebut().isEqual(LocalDate.now())) {
            ligne.setStatutLivraisonLigne(StatutLivraison.EN_ATTENTE);
        } else {
            ligne.setStatutLivraisonLigne(StatutLivraison.NOT_TODAY);
        }

        // Sauvegarder la ligne
        ligne = ligneReservationRepo.save(ligne);
        log.info("Ligne créée avec ID: {}", ligne.getIdLigneReservation());

        // Garder le Set en mémoire cohérent avec la base
        if (reservation.getLigneReservations() != null) {
            reservation.getLigneReservations().add(ligne);
        }

        // Recalculer la période globale de la réservation (min dateDebut / max dateFin)
        recalculerDatesReservation(reservation);

        // Recalculer le montant total
        double ancienMontant = reservation.getMontantTotal() != null ? reservation.getMontantTotal() : 0.0;
        double nouveauMontant = montantCalculService.recalculerEtMettreAJourMontantTotal(reservation);
        verifierEtSynchroniserPaiement(reservation, nouveauMontant);
        reservationRepo.save(reservation);

        log.info("Montant recalculé après ajout nouvelle ligne: {}DT → {}DT (différence: {}DT)",
                ancienMontant, nouveauMontant, nouveauMontant - ancienMontant);

        int stockActuel = produit.getQuantiteDisponible() != null ? produit.getQuantiteDisponible() : 0;

        // Gérer le stock selon le type de produit
        // Le stock global au dépôt ne diminue qu'au lancement de la livraison (EN_COURS).
        if (produit.getTypeProduit() == TypeProduit.AVEC_REFERENCE) {
            affecterInstancesAutomatiquement(ligne, produit, dto.getQuantite(), username);
        }

        // Enregistrer mouvement stock
        if (produit.getTypeProduit() == TypeProduit.AVEC_REFERENCE) {
            for (InstanceProduit instance : ligne.getInstancesReservees()) {
                enregistrerMouvementInstance(
                        instance,
                        TypeMouvement.RESERVATION,
                        "Ajout ligne à réservation " + reservation.getReferenceReservation() +
                                " (produit: " + produit.getNomProduit() + ")",
                        username,
                        reservation
                );
            }
        } else if (reservation.getStatutReservation() == StatutReservation.CONFIRME) {
            enregistrerMouvementStock(
                    produit,
                    dto.getQuantite(),
                    TypeMouvement.RESERVATION,
                    reservation,
                    "Ajout ligne à réservation " + reservation.getReferenceReservation() +
                            " (" + dto.getQuantite() + "x " + produit.getNomProduit() + ")",
                    username,
                    stockActuel,
                    stockActuel
            );
        }

        mettreAJourFactureSiNecessaire(reservation, username);

        return toDto(ligne);
    }

    /**
     * Affecter automatiquement les N premières instances disponibles
     */
    private void affecterInstancesAutomatiquement(LigneReservation ligne, Produit produit, Integer quantite, String username) {
        log.info("Affectation automatique de {} instances du produit ID: {}", quantite, produit.getIdProduit());

        try {
            // Utiliser le service InstanceProduit pour réserver les instances
            List<InstanceProduitResponseDto> instancesReservees = instanceProduitService.reserverInstances(
                    produit.getIdProduit(),
                    quantite,
                    ligne.getIdLigneReservation(),
                    ligne.getDateDebut(),
                    ligne.getDateFin(),
                    username
            );

            // Récupérer les entités pour les associer à la ligne
            List<Long> instanceIds = instancesReservees.stream()
                    .map(InstanceProduitResponseDto::getIdInstance)
                    .toList();
            List<InstanceProduit> instancesTrouvees = instanceProduitRepo.findAllById(instanceIds);

            if (instancesTrouvees.size() != instanceIds.size()) {
                throw new CustomException("Certaines instances réservées sont introuvables en base");
            }

            // Ajouter aux instances existantes (ne pas écraser)
            Set<InstanceProduit> instancesExistantes = ligne.getInstancesReservees();
            if (instancesExistantes == null) {
                instancesExistantes = new HashSet<>();
            }
            instancesExistantes.addAll(instancesTrouvees);
            ligne.setInstancesReservees(instancesExistantes);

            ligneReservationRepo.save(ligne);

            log.info("{} instances affectées avec succès à la ligne {} (total: {})",
                    instancesTrouvees.size(),
                    ligne.getIdLigneReservation(),
                    instancesExistantes.size());

        } catch (Exception e) {
            log.error("Erreur lors de l'affectation des instances: {}", e.getMessage());
            throw new CustomException("Impossible d'affecter les instances: " + e.getMessage());
        }
    }

    // ============================================
    // CONSULTATION DES LIGNES
    // ============================================

    /**
     * Récupérer une ligne par son ID
     */
    @Override
    public LigneReservationResponseDto getLigneReservationById(Long id) {
        log.info("Recherche de la ligne de réservation ID: {}", id);

        LigneReservation ligne = ligneReservationRepo.findById(id)
                .orElseThrow(() -> new ReservationException.ReservationNotFoundException(
                        "Ligne de réservation avec ID " + id + " introuvable"));

        return toDto(ligne);
    }

    /**
     * Récupérer toutes les lignes d'une réservation
     */
    @Override
    public List<LigneReservationResponseDto> getLignesReservationByReservation(Long idReservation) {
        log.info("Récupération des lignes de la réservation ID: {}", idReservation);

        if (!reservationRepo.existsById(idReservation)) {
            throw new ReservationException.ReservationNotFoundException(
                    "Réservation avec ID " + idReservation + " introuvable");
        }

        List<LigneReservation> lignes = ligneReservationRepo.findByReservation_IdReservation(idReservation);

        return lignes.stream()
                .map(this::toDto)
                .collect(Collectors.toList());
    }

    /**
     * Récupérer les lignes contenant un produit spécifique
     */
    @Override
    public List<LigneReservationResponseDto> getLignesReservationByProduit(Long idProduit) {
        log.info("Recherche des lignes contenant le produit ID: {}", idProduit);

        List<LigneReservation> lignes = ligneReservationRepo.findByProduit_IdProduit(idProduit);

        return lignes.stream()
                .map(this::toDto)
                .collect(Collectors.toList());
    }

    /**
     * Récupérer les lignes par statut de livraison
     */
    @Override
    public List<LigneReservationResponseDto> getLignesReservationByStatut(StatutLivraison statut) {
        log.info("Recherche des lignes avec statut: {}", statut);

        List<LigneReservation> lignes = ligneReservationRepo.findByStatutLivraisonLigne(statut);

        return lignes.stream()
                .map(this::toDto)
                .collect(Collectors.toList());
    }

    // ============================================
    // MODIFICATION DES LIGNES
    // ============================================

    /**
     * Modifier une ligne de réservation
     * Permet de changer la quantité, les dates ou les observations
     */
    @Override
    public LigneReservationResponseDto modifierLigneReservation(Long id, LigneReservationRequestDto dto, String username) {
        log.info("Modification de la ligne de réservation ID: {}", id);

        LigneReservation ligne = ligneReservationRepo.findById(id)
                .orElseThrow(() -> new ReservationException.ReservationNotFoundException(
                        "Ligne de réservation avec ID " + id + " introuvable"));

        Reservation reservation = ligne.getReservation();
        Produit produit = ligne.getProduit();

        verifierDroitModificationLigne(reservation, ligne, ligne.getDateDebut(), username);

        Integer ancienneQuantite = ligne.getQuantite();
        Integer nouvelleQuantite = dto.getQuantite();

        LocalDate ancienneDateDebut = ligne.getDateDebut();
        LocalDate ancienneDateFin = ligne.getDateFin();
        LocalDate nouvelleDateDebut = dto.getDateDebut();
        LocalDate nouvelleDateFin = dto.getDateFin();

        if (reservation.getStatutLivraisonRes() == StatutLivraison.LIVREE) {
            throw new CustomException(
                    "Impossible de modifier une ligne d'une réservation livrée. " +
                            "Veuillez contacter l'administration."
            );
        }

        // ----------------------------------------------------
        // GESTION DU CHANGEMENT DE QUANTITÉ
        // ----------------------------------------------------
        if (!ancienneQuantite.equals(nouvelleQuantite)) {
            log.info("Changement de quantité: {} -> {}", ancienneQuantite, nouvelleQuantite);

            if (produit.getTypeProduit() == TypeProduit.AVEC_REFERENCE) {
                gererChangementQuantiteAvecInstances(ligne, ancienneQuantite, nouvelleQuantite, username);
            } else {
                // vérifier uniquement la disponibilité sur la période si la quantité augmente.
                // le stock global ne change qu'au départ de la livraison (EN_COURS).
                int difference = nouvelleQuantite - ancienneQuantite;
                LocalDate debutVerification = dto.getDateDebut() != null ? dto.getDateDebut() : ligne.getDateDebut();
                LocalDate finVerification = dto.getDateFin() != null ? dto.getDateFin() : ligne.getDateFin();

                if (difference > 0) {
                    verifierDisponibilite(produit, difference, debutVerification, finVerification);
                }
            }
        }

        // ---------------------------------------------------------------
        // GESTION DU CHANGEMENT DE DATES (POUR INSTANCES)
        // ---------------------------------------------------------------
        boolean datesOntChange = !ancienneDateDebut.equals(nouvelleDateDebut)
                || !ancienneDateFin.equals(nouvelleDateFin);

        if (datesOntChange && produit.getTypeProduit() == TypeProduit.AVEC_REFERENCE) {
            log.info("Changement de dates pour produit AVEC_REFERENCE: {} -> {} / {} -> {}",
                    ancienneDateDebut, nouvelleDateDebut, ancienneDateFin, nouvelleDateFin);

            boolean instancesDisponiblesSurNouvellePeriode = verifierDisponibiliteInstancesActuelles(
                    ligne,
                    nouvelleDateDebut,
                    nouvelleDateFin,
                    reservation.getIdReservation()
            );

            if (!instancesDisponiblesSurNouvellePeriode) {
                log.warn("Les instances actuelles ne sont pas disponibles sur la nouvelle période");
                log.info("Réaffectation automatique de nouvelles instances disponibles...");

                Set<InstanceProduit> anciennesInstances = new HashSet<>(ligne.getInstancesReservees());
                ligne.setInstancesReservees(new HashSet<>());
                ligneReservationRepo.save(ligne);

                log.info("{} anciennes instances libérées", anciennesInstances.size());

                affecterInstancesAutomatiquement(
                        ligne,
                        produit,
                        nouvelleQuantite,
                        username
                );

                log.info("{} nouvelles instances affectées pour la période {} -> {}",
                        nouvelleQuantite, nouvelleDateDebut, nouvelleDateFin);
            } else {
                log.info("Les instances actuelles sont disponibles sur la nouvelle période");
            }
        }

        // ----------------------------------------------------------------
        // MISE À JOUR DES CHAMPS
        // ----------------------------------------------------------------
        ligne.setQuantite(nouvelleQuantite);
        ligne.setDateDebut(dto.getDateDebut());
        ligne.setDateFin(dto.getDateFin());
        ligne.setObservations(dto.getObservations());

        ligne = ligneReservationRepo.save(ligne);
        log.info("Ligne modifiée avec succès");

        // Recalculer la période globale de la réservation (min dateDebut / max dateFin)
        recalculerDatesReservation(reservation);

        // --------------------------------------------------------------
        // RECALCUL DU MONTANT TOTAL
        // --------------------------------------------------------------
        double ancienMontant = reservation.getMontantTotal() != null ? reservation.getMontantTotal() : 0.0;
        double nouveauMontant = montantCalculService.recalculerEtMettreAJourMontantTotal(reservation);
        verifierEtSynchroniserPaiement(reservation, nouveauMontant);

        reservationRepo.save(reservation);

        log.info("Montant recalculé après modification: {}DT → {}DT (différence: {}DT)",
                ancienMontant, nouveauMontant, nouveauMontant - ancienMontant);

        mettreAJourFactureSiNecessaire(reservation, username);

        return toDto(ligne);
    }

    /**
     * Gérer le changement de quantité pour les produits avec référence
     */
    private void gererChangementQuantiteAvecInstances(LigneReservation ligne, Integer ancienneQte, Integer nouvelleQte, String username) {
        int difference = nouvelleQte - ancienneQte;

        if (difference > 0) {
            log.info("Affectation de {} instances supplémentaires", difference);
            affecterInstancesAutomatiquement(ligne, ligne.getProduit(), difference, username);

        } else if (difference < 0) {
            int nombreALiberer = Math.abs(difference);
            log.info("Libération de {} instances", nombreALiberer);

            List<InstanceProduit> instancesActuelles = new ArrayList<>(ligne.getInstancesReservees());

            List<InstanceProduit> instancesALiberer = instancesActuelles.stream()
                    .sorted(Comparator.comparing(
                            InstanceProduit::getDateProchaineMaintenance,
                            Comparator.nullsLast(Comparator.naturalOrder())
                    ))
                    .limit(nombreALiberer)
                    .toList();

            instancesActuelles.removeAll(instancesALiberer);
            ligne.setInstancesReservees(new HashSet<>(instancesActuelles));
        }
    }

    /**
     * Mettre à jour le statut de livraison d'une ligne
     */
    @Override
    public LigneReservationResponseDto updateStatutLivraison(Long id, StatutLivraison nouveauStatut, String username) {
        log.info("Changement de statut de livraison pour la ligne ID: {} -> {}", id, nouveauStatut);

        LigneReservation ligne = ligneReservationRepo.findById(id)
                .orElseThrow(() -> new ReservationException.ReservationNotFoundException(
                        "Ligne de réservation avec ID " + id + " introuvable"));

        if (nouveauStatut == StatutLivraison.EN_COURS && ligne.getInstancesReservees() != null) {
            for (InstanceProduit instance : ligne.getInstancesReservees()) {
                instance.setStatut(StatutInstance.EN_LIVRAISON);
                instanceProduitRepo.save(instance);
            }
            log.info("{} instances passées en EN_LIVRAISON", ligne.getInstancesReservees().size());
        }

        if (nouveauStatut == StatutLivraison.LIVREE && ligne.getInstancesReservees() != null) {
            for (InstanceProduit instance : ligne.getInstancesReservees()) {
                instance.setStatut(StatutInstance.EN_UTILISATION);
                instanceProduitRepo.save(instance);
            }
            log.info("{} instances passées en EN_UTILISATION", ligne.getInstancesReservees().size());
        }

        switch (nouveauStatut) {
            case EN_ATTENTE:
                log.info("Ligne en préparation");
                break;

            case EN_COURS:
                log.info("Livraison en cours vers le client");

                if (ligne.getProduit().getTypeProduit() == TypeProduit.AVEC_REFERENCE) {
                    if (ligne.getInstancesReservees() != null) {
                        for (InstanceProduit instance : ligne.getInstancesReservees()) {
                            instance.setStatut(StatutInstance.EN_LIVRAISON);
                            instanceProduitRepo.save(instance);

                            enregistrerMouvementInstance(
                                    instance,
                                    TypeMouvement.LIVRAISON,
                                    "Livraison physique vers client - Réservation " +
                                            ligne.getReservation().getReferenceReservation() +
                                            (ligne.getLivraison() != null ?
                                                    " - Livraison " + ligne.getLivraison().getIdLivraison() : ""),
                                    username,
                                    ligne.getReservation()
                            );
                        }
                        log.info("{} instances passées EN_LIVRAISON",
                                ligne.getInstancesReservees().size());
                    }
                } else {
                    int stockActuel = ligne.getProduit().getQuantiteDisponible() != null
                            ? ligne.getProduit().getQuantiteDisponible() : 0;
                    enregistrerMouvementStock(
                            ligne.getProduit(),
                            ligne.getQuantite(),
                            TypeMouvement.LIVRAISON,
                            ligne.getReservation(),
                            "Livraison physique vers client - Réservation " +
                                    ligne.getReservation().getReferenceReservation() +
                                    (ligne.getLivraison() != null ?
                                            " - Livraison " + ligne.getLivraison().getIdLivraison() : ""),
                            username,
                            stockActuel,
                            stockActuel
                    );
                }
                break;

            case LIVREE:
                log.info("Ligne livrée et en utilisation chez le client");

                if (ligne.getProduit().getTypeProduit() == TypeProduit.AVEC_REFERENCE) {
                    if (ligne.getInstancesReservees() != null) {
                        for (InstanceProduit instance : ligne.getInstancesReservees()) {
                            instance.setStatut(StatutInstance.EN_UTILISATION);
                            instanceProduitRepo.save(instance);
                        }
                        log.info("{} instances EN_UTILISATION chez client",
                                ligne.getInstancesReservees().size());
                    }
                }
                break;

            case RETOUR:
                log.info("Début du retour depuis le client");
                if (ligne.getProduit().getTypeProduit() == TypeProduit.AVEC_REFERENCE) {
                    if (ligne.getInstancesReservees() != null) {
                        for (InstanceProduit instance : ligne.getInstancesReservees()) {
                            instance.setStatut(StatutInstance.EN_RETOUR);
                            instanceProduitRepo.save(instance);
                            enregistrerMouvementInstance(
                                    instance,
                                    TypeMouvement.RETOUR,
                                    "Retour en cours depuis client - Réservation " +
                                            ligne.getReservation().getReferenceReservation(),
                                    username,
                                    ligne.getReservation()
                            );
                        }
                        log.info("{} instances EN_RETOUR",
                                ligne.getInstancesReservees().size());
                    }
                } else {
                    int stockActuel = ligne.getProduit().getQuantiteDisponible() != null
                            ? ligne.getProduit().getQuantiteDisponible() : 0;
                    enregistrerMouvementStock(
                            ligne.getProduit(),
                            ligne.getQuantite(),
                            TypeMouvement.RETOUR,
                            ligne.getReservation(),
                            "Retour en cours de " + ligne.getQuantite() + "x " +
                                    ligne.getProduit().getNomProduit() + " depuis client - Réservation " +
                                    ligne.getReservation().getReferenceReservation(),
                            username,
                            stockActuel,
                            stockActuel
                    );
                }
                break;

            case RETOURNEE:
                log.info("Retour validé, stock réintégré");
                if (ligne.getProduit().getTypeProduit() == TypeProduit.AVEC_REFERENCE) {
                    if (ligne.getInstancesReservees() != null && !ligne.getInstancesReservees().isEmpty()) {
                        for (InstanceProduit instance : ligne.getInstancesReservees()) {
                            instance.setStatut(StatutInstance.DISPONIBLE);
                            instanceProduitRepo.save(instance);
                            enregistrerMouvementInstance(
                                    instance,
                                    TypeMouvement.RETOUR,
                                    "Retour validé, instance disponible - Réservation " +
                                            ligne.getReservation().getReferenceReservation(),
                                    username,
                                    ligne.getReservation()
                            );
                            Integer quantiteAvantInst = ligne.getProduit().getQuantiteDisponible();
                            ligne.getProduit().setQuantiteDisponible(quantiteAvantInst + 1);
                            produitRepo.save(ligne.getProduit());
                        }
                        ligne.getInstancesReservees().clear();
                    }
                } else {
                    Integer quantiteAvant = ligne.getProduit().getQuantiteDisponible();
                    Integer quantiteApres = quantiteAvant + ligne.getQuantite();
                    ligne.getProduit().setQuantiteDisponible(quantiteApres);
                    produitRepo.save(ligne.getProduit());
                    enregistrerMouvementStock(
                            ligne.getProduit(),
                            ligne.getQuantite(),
                            TypeMouvement.RETOUR,
                            ligne.getReservation(),
                            "Retour validé, stock réintégré (" + quantiteAvant + "→" +
                                    quantiteApres + ") - Réservation " +
                                    ligne.getReservation().getReferenceReservation(),
                            username,
                            quantiteAvant,
                            quantiteApres
                    );
                    log.info("Stock réintégré: {} → {} (+{})",
                            quantiteAvant, quantiteApres, ligne.getQuantite());
                }
                break;

            default:
                log.warn("Statut non géré: {}", nouveauStatut);
        }

        ligne.setStatutLivraisonLigne(nouveauStatut);
        ligne = ligneReservationRepo.save(ligne);

        return toDto(ligne);
    }

    // ============================================
    // SUPPRESSION DES LIGNES
    // ============================================

    /**
     * Supprimer une ligne de réservation
     */
    @Override
    @Transactional
    public void supprimerLigneReservation(Long id, String username) {
        log.info("Suppression de la ligne de réservation ID: {}", id);
        LigneReservation ligne = ligneReservationRepo.findById(id)
                .orElseThrow(() -> new ReservationException.ReservationNotFoundException(
                        "Ligne de réservation avec ID " + id + " introuvable"));
        Reservation reservation = ligne.getReservation();
        Produit produit = ligne.getProduit();

        verifierDroitModificationLigne(reservation, ligne, ligne.getDateDebut(), username);

        if (reservation.getStatutLivraisonRes() == StatutLivraison.LIVREE) {
            throw new CustomException(
                    "Impossible de supprimer une ligne d'une réservation livrée."
            );
        }

        if (ligneReservationRepo.findByReservation_IdReservation(reservation.getIdReservation()).size() <= 1) {
            throw new CustomException(
                    "Impossible de supprimer le dernier produit de la réservation. Veuillez plutôt annuler la réservation."
            );
        }

        List<InstanceProduit> instancesDeLaLigne = new ArrayList<>();
        if (produit.getTypeProduit() == TypeProduit.AVEC_REFERENCE
                && ligne.getInstancesReservees() != null) {
            instancesDeLaLigne.addAll(ligne.getInstancesReservees());
        }

        int stockAvantSuppression = produit.getQuantiteDisponible() != null
                ? produit.getQuantiteDisponible() : 0;

        // Pour EN_QUANTITE : aucune modification de produit.quantiteDisponible
        // (puisque ni le devis EN_ATTENTE ni la réservation CONFIRME n'ont décrémenté le stock physique).
        if (reservation.getStatutReservation() == StatutReservation.EN_ATTENTE
                && produit.getTypeProduit() == TypeProduit.AVEC_REFERENCE
                && !instancesDeLaLigne.isEmpty()) {
            for (InstanceProduit instance : instancesDeLaLigne) {
                instance.setStatut(StatutInstance.DISPONIBLE);
                instanceProduitRepo.save(instance);
                produit.setQuantiteDisponible(produit.getQuantiteDisponible() + 1);
            }
            log.info("{} instances libérées", instancesDeLaLigne.size());
            produitRepo.save(produit);
        }

        int stockApresSuppression = produit.getQuantiteDisponible() != null
                ? produit.getQuantiteDisponible() : 0;

        if (reservation.getLigneReservations() != null) {
            reservation.getLigneReservations().remove(ligne);
        }
        ligneReservationRepo.delete(ligne);
        ligneReservationRepo.flush();
        log.info("Ligne supprimée avec succès");

        recalculerDatesReservation(reservation);
        double ancienMontant = reservation.getMontantTotal() != null ? reservation.getMontantTotal() : 0.0;
        double nouveauMontant = montantCalculService.recalculerEtMettreAJourMontantTotal(reservation);
        verifierEtSynchroniserPaiement(reservation, nouveauMontant);
        reservationRepo.save(reservation);

        log.info("Montant recalculé: {}DT → {}DT (différence: {}DT)",
                ancienMontant, nouveauMontant, nouveauMontant - ancienMontant);

        mettreAJourFactureSiNecessaire(reservation, username);

        if (produit.getTypeProduit() == TypeProduit.EN_QUANTITE) {
            if (reservation.getStatutReservation() == StatutReservation.CONFIRME) {
                enregistrerMouvementStock(
                        produit,
                        ligne.getQuantite(),
                        TypeMouvement.ANNULATION_RESERVATION,
                        reservation,
                        "Suppression ligne de réservation " + reservation.getReferenceReservation() +
                                " (" + ligne.getQuantite() + "x " + produit.getNomProduit() + ")",
                        username,
                        stockAvantSuppression,
                        stockApresSuppression
                );
            }
        } else {
            if (!instancesDeLaLigne.isEmpty()) {
                for (InstanceProduit instance : instancesDeLaLigne) {
                    enregistrerMouvementInstance(
                            instance,
                            TypeMouvement.ANNULATION_RESERVATION,
                            "Suppression ligne de réservation " + reservation.getReferenceReservation() +
                                    " (instance " + instance.getNumeroSerie() + ")",
                            username,
                            reservation
                    );
                }
            }
        }
    }

    // ============================================
    // STATISTIQUES ET CALCULS
    // ============================================

    /**
     * Calculer le montant total d'une réservation
     */
    @Override
    public Double calculerMontantTotalReservation(Long idReservation) {
        log.info("Calcul du montant total pour la réservation ID: {}", idReservation);

        List<LigneReservation> lignes = ligneReservationRepo.findByReservation_IdReservation(idReservation);

        double montantTotal = lignes.stream()
                .mapToDouble(ligne -> ligne.getQuantite() * ligne.getPrixUnitaire())
                .sum();

        log.info("Montant total calculé: {} TND", montantTotal);
        return montantTotal;
    }

    /**
     * Obtenir les statistiques d'une réservation
     */
    @Override
    public Map<String, Object> getStatistiquesReservation(Long idReservation) {
        log.info("Récupération des statistiques de la réservation ID: {}", idReservation);

        List<LigneReservation> lignes = ligneReservationRepo.findByReservation_IdReservation(idReservation);

        Map<String, Object> stats = new HashMap<>();
        stats.put("nombreLignes", lignes.size());
        stats.put("nombreProduitsTotal", lignes.stream().mapToInt(LigneReservation::getQuantite).sum());
        stats.put("montantTotal", calculerMontantTotalReservation(idReservation));
        stats.put("produitsParCategorie", grouperParCategorie(lignes));

        return stats;
    }

    @Override
    public Set<InstanceProduitResponseDto> getInstancesLigneReservation(Long idLigneReservation) {
        LigneReservation ligne = ligneReservationRepo.findById(idLigneReservation)
                .orElseThrow(() -> new CustomException("Ligne " + idLigneReservation + " n'existe pas"));

        return ligne.getInstancesReservees().stream()
                .map(instanceProduitServiceImpl::toDto)
                .collect(Collectors.toSet());
    }

    /**
     * Grouper les produits par catégorie
     */
    private Map<String, Integer> grouperParCategorie(List<LigneReservation> lignes) {
        return lignes.stream()
                .collect(Collectors.groupingBy(
                        ligne -> ligne.getProduit().getCategorieProduit().toString(),
                        Collectors.summingInt(LigneReservation::getQuantite)
                ));
    }

    private void mettreAJourFactureSiNecessaire(Reservation reservation, String username) {
        try {
            TypeFacture typeFacture = switch (reservation.getStatutReservation()) {
                case EN_ATTENTE -> TypeFacture.DEVIS;
                case CONFIRME -> TypeFacture.PRO_FORMA;
                case TERMINE -> TypeFacture.FINALE;
                default -> null;
            };

            if (typeFacture != null) {
                log.info("Mise à jour automatique de la facture {}...", typeFacture);
                factureService.genererOuMettreAJourFacture(
                        reservation.getIdReservation(),
                        typeFacture,
                        username
                );
                log.info("Facture {} mise à jour avec succès", typeFacture);
            }
        } catch (Exception e) {
            log.error("Erreur mise à jour facture : {}", e.getMessage());
        }
    }

    // ============================================
    // VÉRIFICATIONS ET VALIDATIONS
    // ============================================

    /**
     * Vérifier la disponibilité d'un produit
     */
    private void verifierDisponibilite(Produit produit, Integer quantiteDemandee, LocalDate dateDebut, LocalDate dateFin) {
        log.info("Vérification de disponibilité pour {} unités de {}", quantiteDemandee, produit.getNomProduit());

        if (produit.getTypeProduit() == TypeProduit.AVEC_REFERENCE) {
            int instancesDisponibles =
                    instanceProduitRepo.countInstancesDisponiblesSurPeriode(produit.getIdProduit(), dateDebut, dateFin);

            if (instancesDisponibles < quantiteDemandee) {
                throw new CustomException(String.format(
                        "Instances insuffisantes pour %s. Demandé: %d de plus, Disponible: %d instances",
                        produit.getNomProduit(), quantiteDemandee, instancesDisponibles));
            }
        } else {
            Integer quantiteDisponible = produitService.calculerQuantiteDisponibleSurPeriode(
                    produit.getIdProduit(),
                    dateDebut,
                    dateFin
            );

            if (quantiteDisponible < quantiteDemandee) {
                throw new CustomException(String.format(
                        "Stock insuffisant pour %s. Demandé: %d de plus, Disponible: %d",
                        produit.getNomProduit(), quantiteDemandee, quantiteDisponible));
            }
        }

        log.info("Disponibilité confirmée");
    }

    /**
     * Vérifier si les instances actuellement réservées sont disponibles sur une nouvelle période
     */
    private boolean verifierDisponibiliteInstancesActuelles(
            LigneReservation ligne,
            LocalDate nouvelleDateDebut,
            LocalDate nouvelleDateFin,
            Long reservationExclue) {

        if (ligne.getInstancesReservees() == null || ligne.getInstancesReservees().isEmpty()) {
            return true;
        }

        log.debug("Vérification de {} instances sur la période {} -> {}",
                ligne.getInstancesReservees().size(), nouvelleDateDebut, nouvelleDateFin);

        for (InstanceProduit instance : ligne.getInstancesReservees()) {
            long conflits = ligneReservationRepo.countReservationsForInstanceInPeriodExcludingReservation(
                    instance.getIdInstance(),
                    nouvelleDateDebut,
                    nouvelleDateFin,
                    reservationExclue
            );

            if (conflits > 0) {
                log.warn("Instance {} a {} conflits sur la nouvelle période",
                        instance.getNumeroSerie(), conflits);
                return false;
            }
        }

        log.debug("Toutes les instances sont disponibles");
        return true;
    }

    // ============================================
    // CONVERSION DTO
    // ============================================

    /**
     * Convertir une entité en DTO
     */
    private LigneReservationResponseDto toDto(LigneReservation ligne) {
        Produit produit = ligne.getProduit();

        LigneReservationResponseDto dto = LigneReservationResponseDto.builder()
                .idLigneReservation(ligne.getIdLigneReservation())
                .idProduit(produit.getIdProduit())
                .nomProduit(produit.getNomProduit())
                .codeProduit(produit.getCodeProduit())
                .imageProduit(produit.getImageProduit())
                .quantite(ligne.getQuantite())
                .prixUnitaire(ligne.getPrixUnitaire())
                .sousTotal(ligne.getQuantite() * ligne.getPrixUnitaire())
                .dateDebut(ligne.getDateDebut())
                .dateFin(ligne.getDateFin())
                .statutLivraisonLigne(ligne.getStatutLivraisonLigne())
                .observations(ligne.getObservations())
                .idReservation(ligne.getReservation() != null ? ligne.getReservation().getIdReservation() : null)
                .referenceReservation(ligne.getReservation() != null ? ligne.getReservation().getReferenceReservation() : null)
                .statutReservation(ligne.getReservation() != null && ligne.getReservation().getStatutReservation() != null
                        ? ligne.getReservation().getStatutReservation().name()
                        : null)
                .nomClient(ligne.getReservation() != null && ligne.getReservation().getUtilisateur() != null
                        ? ligne.getReservation().getUtilisateur().getNom()
                        : null)
                .prenomClient(ligne.getReservation() != null && ligne.getReservation().getUtilisateur() != null
                        ? ligne.getReservation().getUtilisateur().getPrenom()
                        : null)
                .emailClient(ligne.getReservation() != null && ligne.getReservation().getUtilisateur() != null
                        ? ligne.getReservation().getUtilisateur().getEmail()
                        : null)
                .build();

        if (ligne.getInstancesReservees() != null && !ligne.getInstancesReservees().isEmpty()) {
            List<String> numerosSeries = ligne.getInstancesReservees().stream()
                    .map(InstanceProduit::getNumeroSerie)
                    .collect(Collectors.toList());
            dto.setNumerosSeries(numerosSeries);
        }

        if (ligne.getLivraison() != null) {
            dto.setIdLivraison(ligne.getLivraison().getIdLivraison());
            dto.setTitreLivraison(ligne.getLivraison().getTitreLivraison());
        }

        return dto;
    }

    // ============================================
    // MÉTHODES - MOUVEMENTS STOCK
    // ============================================

    /**
     * Enregistrer un mouvement de stock pour produits EN_QUANTITE
     */
    private void enregistrerMouvementStock(
            Produit produit,
            Integer quantite,
            TypeMouvement type,
            Reservation reservation,
            String motif,
            String username,
            Integer quantiteAvant,
            Integer quantiteApres) {
        MouvementStock mouvement = new MouvementStock();
        mouvement.setProduit(produit);
        mouvement.setTypeMouvement(type);
        mouvement.setQuantite(quantite);
        mouvement.setQuantiteAvant(quantiteAvant);
        mouvement.setQuantiteApres(quantiteApres);
        mouvement.setMotif(motif);
        mouvement.setEffectuePar(username);
        mouvement.setDateMouvement(LocalDateTime.now());
        if (reservation != null) {
            mouvement.setReferenceReservation(reservation.getReferenceReservation());
            mouvement.setIdReservation(reservation.getIdReservation());
            mouvement.setDateDebut(reservation.getDateDebut());
            mouvement.setDateFin(reservation.getDateFin());
        }
        mouvementStockRepo.save(mouvement);
        log.debug("Mouvement stock: {} - {} ({} → {})", type, motif, quantiteAvant, quantiteApres);
    }

    /**
     * Enregistrer un mouvement pour une instance (produits AVEC_REFERENCE)
     */
    private void enregistrerMouvementInstance(
            InstanceProduit instance,
            TypeMouvement type,
            String motif,
            String username,
            Reservation reservation) {

        MouvementStock mouvement = new MouvementStock();
        mouvement.setProduit(instance.getProduit());
        mouvement.setTypeMouvement(type);
        mouvement.setQuantite(1);
        mouvement.setCodeInstance(instance.getNumeroSerie());
        mouvement.setIdInstance(instance.getIdInstance());
        mouvement.setMotif(motif);
        mouvement.setEffectuePar(username);
        mouvement.setDateMouvement(LocalDateTime.now());

        if (reservation != null) {
            mouvement.setReferenceReservation(reservation.getReferenceReservation());
            mouvement.setIdReservation(reservation.getIdReservation());
        }

        mouvementStockRepo.save(mouvement);

        log.debug("Mouvement instance: {} - {}",
                instance.getNumeroSerie(), type);
    }

    /**
     * Recalculer la période globale de la réservation :
     * dateDebut = plus petite dateDebut des lignes
     * dateFin   = plus grande dateFin des lignes
     */
    private void recalculerDatesReservation(Reservation reservation) {
        List<LigneReservation> lignes = ligneReservationRepo
                .findByReservation_IdReservation(reservation.getIdReservation());

        if (lignes.isEmpty()) {
            log.warn("Plus aucune ligne dans la réservation {}", reservation.getReferenceReservation());
            return;
        }

        LocalDate minDebut = lignes.stream()
                .map(LigneReservation::getDateDebut)
                .min(Comparator.naturalOrder())
                .orElse(reservation.getDateDebut());

        LocalDate maxFin = lignes.stream()
                .map(LigneReservation::getDateFin)
                .max(Comparator.naturalOrder())
                .orElse(reservation.getDateFin());

        reservation.setDateDebut(minDebut);
        reservation.setDateFin(maxFin);
        log.info("Dates réservation recalculées: {} → {}", minDebut, maxFin);
    }

    /**
     * Vérifie que le nouveau total reste supérieur ou égal au montant déjà payé,
     * puis synchronise le statut de paiement de la réservation.
     */
    private void verifierEtSynchroniserPaiement(Reservation reservation, double nouveauMontantTotal) {
        double montantPaye = reservation.getMontantPaye() != null ? reservation.getMontantPaye() : 0.0;

        if (montantPaye > nouveauMontantTotal + 0.01) {
            throw new CustomException(String.format(
                    "Modification impossible : le nouveau montant total (%.2f DT) est inférieur au montant déjà payé (%.2f DT). Veuillez contacter l'administration.",
                    nouveauMontantTotal,
                    montantPaye
            ));
        }

        if (montantPaye <= 0.01) {
            reservation.setStatutPaiement(StatutPaiementRes.EN_ATTENTE_PAIEMENT);
        } else if (montantPaye >= nouveauMontantTotal - 0.01) {
            reservation.setStatutPaiement(StatutPaiementRes.TOTALEMENT_PAYE);
        } else {
            reservation.setStatutPaiement(StatutPaiementRes.PARTIELLEMENT_PAYE);
        }
    }

    /**
     * Vérifie que l'utilisateur a le droit d'ajouter/modifier/supprimer une ligne
     * selon son rôle (Client bloqué le jour J, Admin/Manager autorisé avant livraison)
     * et selon l'état logistique de la réservation / de la ligne.
     */
    private void verifierDroitModificationLigne(
            Reservation reservation,
            LigneReservation ligneCible,
            LocalDate dateDebutDemandee,
            String username) {

        if (reservation.getStatutReservation() == StatutReservation.ANNULE
                || reservation.getStatutReservation() == StatutReservation.TERMINE) {
            throw new CustomException("Impossible de modifier une réservation annulée ou terminée.");
        }

        Set<StatutLivraison> statutsResBloques = Set.of(
                StatutLivraison.LIVREE,
                StatutLivraison.RETOUR,
                StatutLivraison.RETOUR_PARTIEL,
                StatutLivraison.RETOURNEE,
                StatutLivraison.ANNULEE
        );
        if (reservation.getStatutLivraisonRes() != null
                && statutsResBloques.contains(reservation.getStatutLivraisonRes())) {
            throw new CustomException("Impossible de modifier cette réservation : le matériel est déjà livré ou en cours de retour.");
        }

        if (ligneCible != null && ligneCible.getStatutLivraisonLigne() != null) {
            Set<StatutLivraison> statutsLigneBloques = Set.of(
                    StatutLivraison.EN_COURS,
                    StatutLivraison.LIVREE,
                    StatutLivraison.RETOUR,
                    StatutLivraison.RETOUR_PARTIEL,
                    StatutLivraison.RETOURNEE
            );
            if (statutsLigneBloques.contains(ligneCible.getStatutLivraisonLigne())) {
                throw new CustomException(
                        "Impossible de modifier ou supprimer ce produit : sa livraison est déjà en cours ou effectuée."
                );
            }
        }

        if (username != null) {
            Utilisateur currentUser = utilisateurRepo.findByPseudo(username)
                    .orElseThrow(() -> new CustomException("Utilisateur non trouvé"));

            boolean isAdminOuManager = utilisateurRoleRepo
                    .findByUtilisateurIdUtilisateur(currentUser.getIdUtilisateur())
                    .stream()
                    .anyMatch(ur -> {
                        String role = ur.getRole().getNom();
                        return "ADMIN".equals(role) || "MANAGER".equals(role);
                    });

            if (!isAdminOuManager) {
                if (!username.equals(reservation.getUtilisateur().getPseudo())) {
                    throw new CustomException("Vous ne pouvez modifier que vos propres réservations.");
                }

                LocalDate aujourdhui = LocalDate.now();
                boolean reservationDejaCommencee = reservation.getDateDebut() != null
                        && !reservation.getDateDebut().isAfter(aujourdhui);
                boolean dateDemandeeJourJ = dateDebutDemandee != null
                        && !dateDebutDemandee.isAfter(aujourdhui);

                if (reservationDejaCommencee || dateDemandeeJourJ) {
                    throw new CustomException(
                            "Les modifications le jour même de l'événement ne sont plus possibles en ligne. Veuillez contacter l'agence."
                    );
                }
            }
        }
    }
}