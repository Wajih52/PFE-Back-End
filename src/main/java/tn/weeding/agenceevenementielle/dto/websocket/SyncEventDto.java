package tn.weeding.agenceevenementielle.dto.websocket;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SyncEventDto {
    private String module;          //  "RESERVATION", "PAIEMENT", "POINTAGE", "LIVRAISON"
    private String action;          //  "DEVIS_VALIDE", "PAIEMENT_AJOUTE", "ARRIVEE_POINTEE"
    private Long entityId;          // ID de l'objet concerné (optionnel)
    private String message;         // Message optionnel pour un toast côté Angular
    private LocalDateTime timestamp;
}