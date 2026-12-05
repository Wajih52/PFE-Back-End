package tn.weeding.agenceevenementielle.services;

import com.itextpdf.text.DocumentException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tn.weeding.agenceevenementielle.dto.facture.FactureResponseDto;
import tn.weeding.agenceevenementielle.dto.facture.GenererFactureRequestDto;
import tn.weeding.agenceevenementielle.entities.*;
import tn.weeding.agenceevenementielle.entities.enums.StatutFacture;
import tn.weeding.agenceevenementielle.entities.enums.StatutLivraison;
import tn.weeding.agenceevenementielle.entities.enums.StatutPaiementRes;
import tn.weeding.agenceevenementielle.entities.enums.TypeFacture;
import tn.weeding.agenceevenementielle.exceptions.CustomException;
import tn.weeding.agenceevenementielle.repository.FactureRepository;
import tn.weeding.agenceevenementielle.repository.ReservationRepository;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
@Transactional
public class FactureServiceImpl implements FactureServiceInterface {

    private final FactureRepository factureRepository;
    private final ReservationRepository reservationRepository;
    private final CodeGeneratorService codeGeneratorService;
    private final PdfGeneratorService pdfGeneratorService;

    private static final double TVA_TAUX = 0.19; // 19% TVA

    private final RealtimeSyncService realtimeSyncService;

    @Override
    public FactureResponseDto genererFacture(GenererFactureRequestDto request, String username) {
        log.info("Génération de facture {} pour réservation {}", request.getTypeFacture(), request.getIdReservation());

        // Vérifier que la réservation existe
        Reservation reservation = reservationRepository.findById(request.getIdReservation())
                .orElseThrow(() -> new CustomException("Réservation introuvable"));

        // Vérifier qu'une facture du même type n'existe pas déjà
        if (factureRepository.existsByReservation_IdReservationAndTypeFacture(
                request.getIdReservation(), request.getTypeFacture())) {
            throw new CustomException("Une facture de type " + request.getTypeFacture() + " existe déjà pour cette réservation");
        }

        if(request.getTypeFacture()==TypeFacture.PRO_FORMA){
            // Chercher si une facture de ce type existe déjà
            factureRepository
                    .findByReservation_IdReservationAndTypeFacture(request.getIdReservation(), TypeFacture.DEVIS)
                    .stream()
                    .filter(f -> f.getStatutFacture() != StatutFacture.ANNULEE && f.getStatutFacture() != StatutFacture.PAYEE)
                    .forEach(f -> {
                        f.setStatutFacture(StatutFacture.REMPLACEE);
                        factureRepository.save(f);
                    });

        } else if (request.getTypeFacture()==TypeFacture.FINALE) {
            // Chercher si une facture de ce type existe déjà
            List<Facture> facturesPrecedentes = new ArrayList<>();
            facturesPrecedentes.addAll(
                    factureRepository.findByReservation_IdReservationAndTypeFacture(request.getIdReservation(), TypeFacture.DEVIS)
            );
            facturesPrecedentes.addAll(
                    factureRepository.findByReservation_IdReservationAndTypeFacture(request.getIdReservation(), TypeFacture.PRO_FORMA)
            );
            for (Facture f : facturesPrecedentes) {
                if (f.getStatutFacture() != StatutFacture.ANNULEE && f.getStatutFacture() != StatutFacture.PAYEE) {
                    f.setStatutFacture(StatutFacture.REMPLACEE);
                    factureRepository.save(f);
                }
            }
        }

        // Créer la facture
        Facture facture = creerFacture(reservation, request.getTypeFacture(), username);
        facture.setNotes(request.getNotes());
        facture.setConditionsPaiement(request.getConditionsPaiement());

        // Sauvegarder
        facture = factureRepository.save(facture);

        // Générer le PDF
        try {
            String cheminPDF = pdfGeneratorService.genererPdfFacture(facture);
            facture.setCheminPDF(cheminPDF);
            facture = factureRepository.save(facture);
        } catch (DocumentException | IOException e) {
            log.error(" Erreur génération PDF : {}", e.getMessage());
            throw new CustomException("Erreur lors de la génération du PDF : " + e.getMessage());
        }

        log.info(" Facture générée : {}", facture.getNumeroFacture());

        notifierMiseAJourFacture("FACTURE_GENEREE", facture.getReservation().getIdReservation(), "Facture " + facture.getNumeroFacture() + " générée");
        return convertToDto(facture);
    }

    @Override
    public FactureResponseDto genererFactureAutomatique(Long idReservation, TypeFacture typeFacture, String username) {
        GenererFactureRequestDto request = GenererFactureRequestDto.builder()
                .idReservation(idReservation)
                .typeFacture(typeFacture)
                .build();

        return genererFacture(request, username);
    }

    /**
     * Génère ou met à jour une facture selon qu'elle existe déjà ou non
     * Utilisée pour maintenir une seule facture par type et réservation
     */
    @Override
    public FactureResponseDto genererOuMettreAJourFacture(Long idReservation, TypeFacture typeFacture, String username) {
        log.info(" Génération ou mise à jour facture {} pour réservation {}", typeFacture, idReservation);

        Reservation reservation = reservationRepository.findById(idReservation)
                .orElseThrow(() -> new CustomException("Réservation introuvable"));

        // Chercher si une facture de ce type existe déjà
        Optional<Facture> factureExistante = factureRepository
                .findByReservation_IdReservationAndTypeFacture(idReservation, typeFacture)
                .stream()
                .findFirst();

        if (factureExistante.isPresent()) {
            //  Mise à jour de la facture existante
            log.info(" Facture {} existante trouvée, mise à jour...", typeFacture);
            return regenererPdfFacture(factureExistante.get().getIdFacture(), username);
        } else {
            // Création d'une nouvelle facture
            log.info(" Aucune facture {} trouvée, création...", typeFacture);
            GenererFactureRequestDto request = GenererFactureRequestDto.builder()
                    .idReservation(idReservation)
                    .typeFacture(typeFacture)
                    .build();
            return genererFacture(request, username);
        }
    }


    @Override
    public FactureResponseDto getFactureById(Long idFacture) {
        Facture facture = factureRepository.findById(idFacture)
                .orElseThrow(() -> new CustomException("Facture introuvable"));
        return convertToDto(facture);
    }

    @Override
    public FactureResponseDto getFactureByNumero(String numeroFacture) {
        Facture facture = factureRepository.findByNumeroFacture(numeroFacture)
                .orElseThrow(() -> new CustomException("Facture introuvable"));
        return convertToDto(facture);
    }

    @Override
    public List<FactureResponseDto> getFacturesByReservation(Long idReservation) {
        return factureRepository.findByReservation_IdReservation(idReservation)
                .stream()
                .map(this::convertToDto)
                .collect(Collectors.toList());
    }

    @Override
    public List<FactureResponseDto> getFacturesByClient(Long idClient) {
        return factureRepository.findByReservation_Utilisateur_IdUtilisateur(idClient)
                .stream()
                .map(this::convertToDto)
                .collect(Collectors.toList());
    }

    @Override
    public List<FactureResponseDto> getAllFactures() {
        return factureRepository.findAll()
                .stream()
                .map(this::convertToDto)
                .collect(Collectors.toList());
    }

    @Override
    public List<FactureResponseDto> getFacturesByStatut(StatutFacture statut) {
        return factureRepository.findByStatutFacture(statut)
                .stream()
                .map(this::convertToDto)
                .collect(Collectors.toList());
    }

    @Override
    public List<FactureResponseDto> getFacturesByType(TypeFacture type) {
        return factureRepository.findByTypeFacture(type)
                .stream()
                .map(this::convertToDto)
                .collect(Collectors.toList());
    }

    @Override
    public byte[] telechargerPdfFacture(Long idFacture) {
        Facture facture = factureRepository.findById(idFacture)
                .orElseThrow(() -> new CustomException("Facture introuvable"));

        if (facture.getCheminPDF() == null) {
            throw new CustomException("PDF non disponible pour cette facture");
        }

        try {
            return Files.readAllBytes(Paths.get(facture.getCheminPDF()));
        } catch (IOException e) {
            log.error(" Erreur lecture PDF : {}", e.getMessage());
            throw new CustomException("Erreur lors de la lecture du PDF");
        }
    }

    @Override
    public FactureResponseDto updateStatutFacture(Long idFacture, StatutFacture nouveauStatut, String username) {
        Facture facture = factureRepository.findById(idFacture)
                .orElseThrow(() -> new CustomException("Facture introuvable"));

        facture.setStatutFacture(nouveauStatut);
        facture = factureRepository.save(facture);

        log.info("Statut facture mis à jour : {} -> {}", facture.getNumeroFacture(), nouveauStatut);
        notifierMiseAJourFacture("FACTURE_STATUT_MODIFIE", facture.getReservation().getIdReservation(), null);
        return convertToDto(facture);
    }

    @Override
    public FactureResponseDto regenererPdfFacture(Long idFacture, String username) {
        log.info(" Mise à jour de la facture ID: {}", idFacture);

        Facture facture = factureRepository.findById(idFacture)
                .orElseThrow(() -> new CustomException("Facture introuvable"));

        // Vérifier que la facture peut être mise à jour
        if (facture.getStatutFacture() == StatutFacture.PAYEE) {
            throw new CustomException("Impossible de modifier une facture payée");
        }

        if (facture.getStatutFacture() == StatutFacture.ANNULEE) {
            throw new CustomException("Impossible de modifier une facture annulée");
        }

        if (facture.getStatutFacture() == StatutFacture.REMPLACEE) {
            throw new CustomException("Impossible de modifier une facture remplacée (document archivé)");
        }

        // Vérifier que c'est un DEVIS ou PRO_FORMA
        if (facture.getTypeFacture() == TypeFacture.FINALE &&
                facture.getReservation().getStatutLivraisonRes() == StatutLivraison.LIVREE) {
            throw new CustomException("Impossible de modifier une facture finale après livraison");
        }

        // Mettre à jour les montants
        facture = mettreAJourMontantsFacture(facture, facture.getReservation());

        // Régénérer le PDF
        try {
            String cheminPDF = pdfGeneratorService.genererPdfFacture(facture);
            facture.setCheminPDF(cheminPDF);
            facture = factureRepository.save(facture);

            log.info(" Facture mise à jour : {}", facture.getNumeroFacture());

            notifierMiseAJourFacture("FACTURE_MISE_A_JOUR", facture.getReservation().getIdReservation(), "Facture " + facture.getNumeroFacture() + " mise à jour");

            return convertToDto(facture);
        } catch (DocumentException | IOException e) {
            log.error(" Erreur mise à jour PDF : {}", e.getMessage());
            throw new CustomException("Erreur lors de la mise à jour du PDF");
        }
    }

    // ===== MÉTHODES PRIVÉES =====

    private Facture creerFacture(Reservation reservation, TypeFacture typeFacture, String username) {
        String numeroFacture = codeGeneratorService.genererNumeroFacture(typeFacture);
        StatutFacture statut = determinerStatutInitial(typeFacture, reservation);
        LocalDate dateEcheance = typeFacture == TypeFacture.FINALE
                ? LocalDate.now().plusDays(30)
                : null;

        Facture facture = new Facture();
        facture.setReservation(reservation);
        facture.setNumeroFacture(numeroFacture);
        facture.setTypeFacture(typeFacture);
        facture.setStatutFacture(statut);
        facture.setDateCreation(LocalDateTime.now());
        facture.setDateEcheance(dateEcheance);
        facture.setGenerePar(username);

        mettreAJourMontantsFacture(facture, reservation);

        log.info("Calculs facture : Statut={}, Remise={}DT, HT={}DT, TVA={}DT, TTC={}DT",
                facture.getStatutFacture(),
                facture.getMontantRemise(),
                facture.getMontantHT(),
                facture.getMontantTVA(),
                facture.getMontantTTC());

        return facture;
    }

    private StatutFacture determinerStatutInitial(TypeFacture typeFacture, Reservation reservation) {
        return switch (typeFacture) {
            case PRO_FORMA -> StatutFacture.EN_ATTENTE_LIVRAISON;
            case FINALE -> {
                double total = reservation.getMontantTotal() != null ? reservation.getMontantTotal() : 0.0;
                double paye = reservation.getMontantPaye() != null ? reservation.getMontantPaye() : 0.0;
                boolean dejaSoldee = reservation.getStatutPaiement() == StatutPaiementRes.TOTALEMENT_PAYE
                        || (total > 0 && paye >= total - 0.01);
                yield  dejaSoldee ? StatutFacture.PAYEE : StatutFacture.A_REGLER;
            }
            default -> StatutFacture.EN_ATTENTE_VALIDATION_CLIENT;
        };
    }

    private FactureResponseDto convertToDto(Facture facture) {
        Reservation reservation = facture.getReservation();
        Utilisateur client = reservation.getUtilisateur();

        return FactureResponseDto.builder()
                .idFacture(facture.getIdFacture())
                .numeroFacture(facture.getNumeroFacture())
                .typeFacture(facture.getTypeFacture())
                .statutFacture(facture.getStatutFacture())
                .dateCreation(facture.getDateCreation())
                .dateEcheance(facture.getDateEcheance())
                .montantHT(facture.getMontantHT())
                .montantTVA(facture.getMontantTVA())
                .montantTTC(facture.getMontantTTC())
                .montantRemise(facture.getMontantRemise())
                .notes(facture.getNotes())
                .conditionsPaiement(facture.getConditionsPaiement())
                .cheminPDF(facture.getCheminPDF())
                .idReservation(reservation.getIdReservation())
                .referenceReservation(reservation.getReferenceReservation())
                .nomClient(client.getNom())
                .prenomClient(client.getPrenom())
                .emailClient(client.getEmail())
                .telephoneClient(client.getTelephone()!=null ?client.getTelephone().toString(): "")
                .generePar(facture.getGenerePar())
                .build();
    }

    /**
     * Méthode helper pour mettre à jour les montants d'une facture
     */
    private Facture mettreAJourMontantsFacture(Facture facture, Reservation reservation) {
        // Recalculer les montants (même logique que dans creerFacture)
        double montantTotalSansRemise = 0.0;
        for (LigneReservation ligne : reservation.getLigneReservations()) {
            long nbrJours = ChronoUnit.DAYS.between(
                    ligne.getDateDebut(),
                    ligne.getDateFin()
            ) + 1;
            montantTotalSansRemise += ligne.getQuantite() * ligne.getPrixUnitaire() * nbrJours;
        }

        double montantRemise = 0.0;
        if (reservation.getRemiseMontant() != null && reservation.getRemiseMontant() > 0) {
            montantRemise = reservation.getRemiseMontant();
        } else if (reservation.getRemisePourcentage() != null && reservation.getRemisePourcentage() > 0) {
            montantRemise = montantTotalSansRemise * (reservation.getRemisePourcentage() / 100.0);
        }

        double montantTTC = Math.max(0.0, montantTotalSansRemise - montantRemise);
        double montantHT = montantTTC / (1 + TVA_TAUX);
        double montantTVA = montantTTC - montantHT;

        facture.setMontantHT(montantHT);
        facture.setMontantTVA(montantTVA);
        facture.setMontantRemise(montantRemise);
        facture.setMontantTTC(montantTTC);

        return facture;
    }

    /**
     *  Met à jour la facture DEVIS de manière sûre
     *
     */
    @Transactional
    public void mettreAJourFactureDevisSafe(Long idReservation) {
        try {
            log.info(" Mise à jour sécurisée de la facture DEVIS pour réservation {}", idReservation);

            Reservation reservation = reservationRepository.findById(idReservation)
                    .orElseThrow(() -> new CustomException("Réservation introuvable"));

            Optional<Facture> factureDevis = factureRepository
                    .findByReservation_IdReservationAndTypeFacture(
                            idReservation,
                            TypeFacture.DEVIS
                    )
                    .stream()
                    .findFirst();

            if (factureDevis.isPresent()) {
                Facture facture = factureDevis.get();
                facture = mettreAJourMontantsFacture(facture, reservation);
                String cheminPDF = pdfGeneratorService.genererPdfFacture(facture);
                facture.setCheminPDF(cheminPDF);
                factureRepository.save(facture);
                notifierMiseAJourFacture("FACTURE_MISE_A_JOUR", idReservation, "Devis " + facture.getNumeroFacture() + " mis à jour");
                log.info(" Facture DEVIS {} mise à jour avec succès",
                        facture.getNumeroFacture());
            }
        } catch (Exception e) {
            log.error(" Erreur lors de la mise à jour de la facture DEVIS : {}",
                    e.getMessage(), e);
        }
    }

    @Override
    public void annulerFacturesReservation(Long idReservation) {
        List<Facture> factures = factureRepository.findByReservation_IdReservation(idReservation);
        boolean auMoinsUneAnnulee = false;

        for (Facture facture : factures) {
            if (facture.getStatutFacture() != StatutFacture.PAYEE
                    && facture.getStatutFacture() != StatutFacture.ANNULEE
                    && facture.getStatutFacture() != StatutFacture.REMPLACEE) {
                facture.setStatutFacture(StatutFacture.ANNULEE);
                factureRepository.save(facture);
                auMoinsUneAnnulee = true;
                log.info("Facture {} ({}) passée au statut ANNULEE", facture.getNumeroFacture(), facture.getTypeFacture());
            }
        }

        if (auMoinsUneAnnulee) {
            notifierMiseAJourFacture("FACTURE_ANNULEE", idReservation, null);
        }
    }

    @Override
    public void rafraichirPdfApresPaiement(Long idReservation) {
        try {
            Reservation reservation = reservationRepository.findById(idReservation)
                    .orElseThrow(() -> new CustomException("Réservation introuvable"));

            List<Facture> facturesActives = factureRepository.findByReservation_IdReservation(idReservation)
                    .stream()
                    .filter(f -> f.getTypeFacture() == TypeFacture.FINALE || f.getTypeFacture() == TypeFacture.PRO_FORMA)
                    .filter(f -> f.getStatutFacture() != StatutFacture.ANNULEE && f.getStatutFacture() != StatutFacture.REMPLACEE)
                    .toList();

            double total = reservation.getMontantTotal() != null ? reservation.getMontantTotal() : 0.0;
            double paye = reservation.getMontantPaye() != null ? reservation.getMontantPaye() : 0.0;
            boolean soldee = reservation.getStatutPaiement() == StatutPaiementRes.TOTALEMENT_PAYE
                    || (total > 0 && paye >= total - 0.01);

            for (Facture facture : facturesActives) {
                if (facture.getTypeFacture() == TypeFacture.FINALE) {
                    facture.setStatutFacture(soldee ? StatutFacture.PAYEE : StatutFacture.A_REGLER);
                }
                String cheminPDF = pdfGeneratorService.genererPdfFacture(facture);
                facture.setCheminPDF(cheminPDF);
                factureRepository.save(facture);
                log.info("PDF de la facture {} rafraîchi après paiement (payé: {} DT)", facture.getNumeroFacture(), paye);
            }

            if (!facturesActives.isEmpty()) {
                notifierMiseAJourFacture("FACTURE_MISE_A_JOUR", idReservation, "Facture mise à jour suite au paiement");
            }
        } catch (Exception e) {
            log.error("Erreur lors du rafraîchissement du PDF après paiement pour réservation {} : {}", idReservation, e.getMessage(), e);
        }
    }

    @Override
    public void marquerProFormaLivree(Long idReservation) {
        List<Facture> proFormas = factureRepository
                .findByReservation_IdReservationAndTypeFacture(idReservation, TypeFacture.PRO_FORMA);

        boolean modifiee = false;
        for (Facture facture : proFormas) {
            if (facture.getStatutFacture() == StatutFacture.EN_ATTENTE_LIVRAISON) {
                facture.setStatutFacture(StatutFacture.LIVREE);
                factureRepository.save(facture);
                modifiee = true;
                log.info("Facture PRO_FORMA {} passée au statut LIVREE", facture.getNumeroFacture());
            }
        }

        if (modifiee) {
            notifierMiseAJourFacture("FACTURE_STATUT_MODIFIE", idReservation, null);
        }
    }


    private void notifierMiseAJourFacture(String action, Long idReservation, String message) {
        Runnable envoi = () -> realtimeSyncService.notifyUpdate("FACTURE", action, idReservation, message);

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    envoi.run();
                }
            });
        } else {
            envoi.run();
        }
    }
}